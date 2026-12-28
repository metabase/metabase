(ns ^:mb/once metabase.core.crac-test
  "Makes a real image of Metabase, and restores copies of it, with the launcher in .github/crac.
  It runs only if CRAC_JAVA_HOME names a JDK with CRaC, such as Azul Zulu 25 with CRaC, and the tests' app DB is H2."
  (:require
   [clojure.java.io :as io]
   [clojure.java.jdbc :as jdbc]
   [clojure.java.shell :as sh]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.core.process-test-util :as ptu]
   [metabase.test.embedded-postgres.core :as embedded-postgres]
   [metabase.test.util :as tu]
   [metabase.util :as u]
   [metabase.util.log :as log])
  (:import
   (clojure.lang ExceptionInfo)
   (com.sun.net.httpserver HttpExchange HttpHandler HttpServer)
   (java.io File)
   (java.net InetAddress InetSocketAddress ServerSocket)
   (java.nio.file Files Path)
   (java.util.concurrent TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private crac-java-home (System/getenv "CRAC_JAVA_HOME"))

(defn- run-here? []
  (when (seq crac-java-home)
    (is (ptu/run-here?) "CRAC_JAVA_HOME is set, so these tests must not be skipped")))

(defn- start-original! ^Process [image plugins-dir env]
  (ptu/start-process! crac-java-home
                      (list* (str "-XX:CRaCCheckpointTo=" image)
                             "--add-opens" "java.desktop/sun.font=ALL-UNNAMED"
                             (ptu/metabase-args 'metabase.core.crac-test-process ".github/crac/src"))
                      (merge (ptu/metabase-env plugins-dir)
                             {"MB_HTTP_CHANNEL_ALLOWED_NETWORKS" "allow-all"}
                             env)))

(defn- start-copy! ^Process [image settings]
  (ptu/start-process! crac-java-home
                      [(str "-XX:CRaCRestoreFrom=" image)]
                      {"METABASE_CRAC_COPY" (pr-str settings)}))

(defn- wait-for-exit
  "The exit code of `process`, or nil if it is still running after `timeout-ms`."
  [^Process process timeout-ms]
  (when (.waitFor process timeout-ms TimeUnit/MILLISECONDS)
    (.exitValue process)))

(defn- output
  "The last 200 lines that a process which has exited printed."
  [{:keys [finished log]}]
  (deref finished 10000 nil)
  (str/join "\n" @log))

(defn- fail-with-output!
  "Throw an exception with `message` and the output of a process, which is killed first if it is still running."
  [message ^Process process talk]
  (let [exit-code (wait-for-exit process 0)
        threads   (when-not exit-code
                    (:out (sh/sh "timeout" "20" (str (io/file crac-java-home "bin" "jstack")) (str (.pid process)))))]
    (.waitFor (.destroyForcibly process))
    (throw (ex-info (format "%s (%s). The end of its output:\n%s\n%s"
                            message
                            (if exit-code (str "exit code " exit-code) "it was still running")
                            (output talk)
                            (or threads ""))
                    {:exit-code exit-code}))))

(defn- do-with-webhook-server!
  "Call `f` with the URL of an HTTP server and an atom of the paths that requests to it had."
  [f]
  (let [paths  (atom [])
        server (HttpServer/create (InetSocketAddress. (InetAddress/getByName "localhost") 0) 0)]
    (.createContext server "/" (reify HttpHandler
                                 (^void handle [_ ^HttpExchange exchange]
                                   (swap! paths conj (str (.getRequestURI exchange)))
                                   (.readAllBytes (.getRequestBody exchange))
                                   (.sendResponseHeaders exchange 200 -1)
                                   (.close exchange))))
    (.start server)
    (try
      (f (format "http://localhost:%d" (.getPort (.getAddress server))) paths)
      (finally
        (.stop server 0)))))

(defn- send-notification!
  [port session card-id url]
  (let [channel-id (:id (ptu/request port :post "channel"
                                     {:session session
                                      :body    {:name        url
                                                :type        "channel/http"
                                                :details     {:url url, :auth-method "none", :auth-info {}}}}))
        notification (ptu/request port :post "notification"
                                  {:session session
                                   :body    {:payload_type  "notification/card"
                                             :payload       {:card_id card-id, :send_condition "has_result"}
                                             :subscriptions []
                                             :handlers      [{:channel_type "channel/http"
                                                              :channel_id   channel-id}]}})]
    (ptu/request port :post (format "notification/%d/send" (:id notification)) {:session session, :body {}})))

(defn- wait-until-healthy! [{:keys [^Process process port number] :as copy}]
  (u/poll {:thunk       #(or (not (.isAlive process)) (ptu/listening? port))
           :done?       true?
           :timeout-ms  60000
           :interval-ms 10})
  (when-not (and (.isAlive process) (ptu/listening? port))
    (fail-with-output! (format "Copy %s was not restored" number) process copy)))

(defn- kill! [{:keys [^Process process]}]
  (.waitFor (.destroyForcibly process)))

(defn- log-dir [image number]
  (str image "-logs-" number))

(defn- log-file [image number]
  (io/file (log-dir image number) "test-log.json"))

(defn- restore-copies!
  "Restore one copy per number in `numbers`, all at once, on app DBs named after them. Returns a map for each copy.
  If one of them does not answer, kills them all and throws."
  [image numbers]
  (let [timer  (u/start-timer)
        copies (mapv (fn [number]
                       (let [port         (tu/find-free-port)
                             metrics-port (tu/find-free-port)
                             process (start-copy! image {:number  number
                                                         :log-dir (log-dir image number)
                                                         :resume  {:web-server {:port port}
                                                                   :prometheus {:port metrics-port}
                                                                   :app-db     {:mb-db-dbname (str "copy_" number)}}})]
                         (merge {:number number, :port port, :metrics-port metrics-port, :process process}
                                (ptu/talk-to! process))))
                     numbers)]
    (try
      (mapv deref (mapv (fn [copy]
                          (future
                            (wait-until-healthy! copy)
                            (assoc copy :restore-ms (u/since-ms timer))))
                        copies))
      (catch Throwable e
        (run! kill! copies)
        (throw e)))))

(defn- add-replies
  "Add to `copy` its `:random` numbers, and the first two `:messages` that it handles, sorted."
  [{:keys [reply] :as copy}]
  (let [replies (vec (repeatedly 3 #(reply 60000)))]
    (assoc copy
           :random   (some :random replies)
           :messages (sort (mapcat :messages replies)))))

(defn- unread-reply
  "The next reply of a process that has exited, or nil if there is none."
  [{:keys [reply]}]
  (try
    (reply 10000)
    (catch ExceptionInfo _ nil)))

(defn- check-copy!
  [{:keys [number port metrics-port messages]} card-id webhook-url webhook-paths]
  (testing (str "copy " number)
    (let [session      (ptu/log-in-session port)
          warehouse-id (:id (first (:data (ptu/request port :get "database" {:session session}))))
          card-name    (str "Marmalade " number)]
      (testing "a warehouse query works"
        (is (= [[number]] (ptu/query-warehouse port session warehouse-id (str "SELECT " number)))))
      (testing "a notification is sent"
        (send-notification! port session card-id (str webhook-url "/copy-" number))
        (is (= [(str "/copy-" number)]
               (u/poll {:thunk       (fn [] (filterv #{(str "/copy-" number)} @webhook-paths))
                        :done?       seq
                        :timeout-ms  30000
                        :interval-ms 50}))))
      (testing "a queued message is handled, and so is one that was in the app DB at the checkpoint"
        (is (= ["from the copy" "from the original"] messages)))
      (testing "metrics are served on a port of its own"
        (is (str/includes? (slurp (format "http://localhost:%d/metrics" metrics-port)) "jvm_threads")))
      (testing "search finds a new card, and none of another copy"
        (ptu/create-card! port session warehouse-id card-name)
        (is (= #{card-name}
               (u/poll {:thunk       #(ptu/search-names port session "Marmalade")
                        :done?       seq
                        :timeout-ms  30000
                        :interval-ms 50})))))))

(defn- report!
  "Log a `line` of the measurements, and add it to the Markdown file that CRAC_MEASUREMENTS_FILE names, if it is set."
  [line]
  ;; at the level that the test log config lets through to the console
  (log/fatal line)
  (when-let [file (not-empty (System/getenv "CRAC_MEASUREMENTS_FILE"))]
    (spit file (str line "\n") :append true)))

(defn- megabytes [bytes]
  (quot bytes (* 1024 1024)))

(defn- free-disk-mb [dir]
  (megabytes (.getUsableSpace (io/file dir))))

(defn- proc-mb
  "The value in MB of the line `field` of a file in /proc."
  [file field]
  (let [[_ kb] (re-find (re-pattern (str "(?m)^" field ":\\s+(\\d+) kB"))
                        ;; `slurp` fails on files in /proc
                        (Files/readString (Path/of file (into-array String []))))]
    (quot (parse-long kb) 1024)))

(defn- copy-mb
  "The real memory of a copy, with its share of the memory that copies have in common."
  [{:keys [^Process process]}]
  (proc-mb (format "/proc/%d/smaps_rollup" (.pid process)) "Pss"))

(defn- use-copy!
  "Log in, query the warehouse, save a card, and search, as the first requests to a Metabase do."
  [{:keys [port number]}]
  (let [session      (ptu/log-in-session port)
        warehouse-id (:id (first (:data (ptu/request port :get "database" {:session session}))))]
    (dotimes [_ 20]
      (ptu/query-warehouse port session warehouse-id "SELECT 1"))
    (ptu/create-card! port session warehouse-id (str "Measured " number))
    (ptu/search-names port session "Measured")))

(defn- measure-copies!
  "For 1 to 4 copies, restore that many at once, use them all at the same time, report what they took, and kill them."
  [image create!]
  (report! (str "| Copies | Answered after (ms) | MB per copy when it answered | MB per copy after requests "
                "| Available memory before → after (MB) | Free disk (MB) |"))
  (report! "|---|---|---|---|---|---|")
  (doseq [copy-count [1 2 3 4]
          :let       [numbers (mapv #(+ (* 10 copy-count) %) (range 1 (inc copy-count)))]]
    (doseq [number numbers]
      (create! (format "copy_%d TEMPLATE original" number)))
    (let [available #(proc-mb "/proc/meminfo" "MemAvailable")
          before    (available)
          copies    (restore-copies! image numbers)]
      (try
        (let [idle-mb (mapv copy-mb copies)]
          (run! deref (mapv #(future (use-copy! %)) copies))
          (report! (format "| %d | %s | %s | %s | %d → %d | %d |"
                           copy-count
                           (str/join ", " (map #(format "%.0f" (:restore-ms %)) copies))
                           (str/join ", " idle-mb)
                           (str/join ", " (map copy-mb copies))
                           before (available)
                           (free-disk-mb image))))
        (finally
          (run! kill! copies))))))

(defn- check-failed-restore! [image]
  (testing "a copy that cannot resume exits at once, and says why"
    (with-open [server (ServerSocket. 0 1 (InetAddress/getByName "localhost"))]
      (let [process (start-copy! image {:number  3
                                        :log-dir (log-dir image 3)
                                        :resume  {:web-server {:port (.getLocalPort server)}
                                                  :prometheus {:port (tu/find-free-port)}
                                                  :app-db     {:mb-db-dbname "copy_1"}}})
            talk    (ptu/talk-to! process)]
        (is (= 1 (wait-for-exit process 60000)))
        (is (str/includes? (output talk) "Address already in use"))))
    (let [process (start-copy! (str image "-missing") {:number 3})
          talk    (ptu/talk-to! process)]
      (is (pos? (wait-for-exit process 60000)))
      (is (str/includes? (output talk) (str image "-missing"))))))

(deftest ^:synchronized copies-of-one-image-test
  (when (run-here?)
    (embedded-postgres/with-system [system {::embedded-postgres/db-server {}}]
      (let [db-port (get-in system [::embedded-postgres/db-server ::embedded-postgres/port])
            server  {:connection-uri (format "jdbc:postgresql://localhost:%d/postgres?user=postgres" db-port)}
            create! #(jdbc/execute! server [(str "CREATE DATABASE " %)] {:transaction? false})
            port    (tu/find-free-port)]
        (run! create! ["original" "warehouse"])
        (do-with-webhook-server!
         (fn [webhook-url webhook-paths]
           (ptu/do-with-private-dir
            (fn [dir]
              (let [image    (str (io/file dir "image"))
                    original (start-original! image
                                              (io/file dir "plugins")
                                              {"MB_JETTY_PORT" (str port)
                                               "MB_PROMETHEUS_SERVER_PORT" (str (tu/find-free-port))
                                               "MB_DB_TYPE"    "postgres"
                                               "MB_DB_HOST"    "localhost"
                                               "MB_DB_PORT"    (str db-port)
                                               "MB_DB_DBNAME"  "original"
                                               "MB_DB_USER"    "postgres"})
                    processes (atom [original])]
                (try
                  (let [{:keys [reply send!] :as talk} (ptu/talk-to! original)
                        _                              (reply ptu/boot-timeout-ms)
                        _                              (ptu/set-up-admin! port)
                        session                        (ptu/log-in-session port)
                        warehouse-id                   (ptu/add-warehouse! port session db-port "warehouse")
                        card-id                        (ptu/create-card! port session warehouse-id "Lemon curd")
                        ;; so that the image is of a Metabase that has used a warehouse pool and sent a notification
                        _                              (is (= [[0]] (ptu/query-warehouse port session warehouse-id
                                                                                         "SELECT 0")))
                        _                              (send-notification! port session card-id
                                                                           (str webhook-url "/original"))
                        free-disk-before               (free-disk-mb dir)
                        timer                          (u/start-timer)]
                    (send! "")
                    (when-not (= 137 (wait-for-exit original 120000))
                      (fail-with-output! "The checkpoint failed" original talk))
                    (is (nil? (unread-reply talk))
                        "the original must not handle its message, so that the copies have one to handle")
                    (let [checkpoint-ms (u/since-ms timer)]
                      (report! (format "Checkpoint: %.0f ms. Image: %d MB. Free disk: %d MB before, %d MB after."
                                       checkpoint-ms
                                       (megabytes (transduce (map #(.length ^File %)) + (file-seq (io/file image))))
                                       free-disk-before
                                       (free-disk-mb dir)))
                      (report! (format "Machine: %d CPUs, %d MB of memory.\n"
                                       (.availableProcessors (Runtime/getRuntime))
                                       (proc-mb "/proc/meminfo" "MemTotal")))
                      (run! create! ["copy_1 TEMPLATE original" "copy_2 TEMPLATE original"])
                      (let [copies  (restore-copies! image [1 2])
                            _       (swap! processes into (map :process) copies)
                            copies  (mapv add-replies copies)
                            randoms (map :random copies)]
                        (testing "the copies draw different random numbers"
                          (is (= #{} (into #{} (filter #(apply = (map % randoms))) (keys (first randoms))))))
                        (doseq [copy copies]
                          (check-copy! copy card-id webhook-url webhook-paths))
                        (testing "each copy logs to a file of its own"
                          (is (= [["copy 1"] ["copy 2"]]
                                 (for [number [1 2]]
                                   (->> (slurp (log-file image number))
                                        (re-seq #"This is (copy \d)")
                                        (mapv second))))))
                        (testing "a copy shuts down as any Metabase does"
                          (let [{:keys [^Process process number] :as copy} (first copies)]
                            (.destroy process)
                            (is (some? (wait-for-exit process 60000)))
                            (is (re-find #"Metabase Shutdown COMPLETE(?!, with)" (slurp (log-file image number))))
                            (is (nil? (unread-reply copy))
                                "it handled no message twice")))
                        (testing "and the other one goes on, and still has the fonts that a notification needs"
                          (let [{:keys [port]} (second copies)]
                            (send-notification! port (ptu/log-in-session port) card-id (str webhook-url "/after-exit"))
                            (is (= 1 (count (filter #{"/after-exit"} @webhook-paths))))))
                        (testing "and a new copy can take its place"
                          (create! "copy_4 TEMPLATE original")
                          (let [[copy] (restore-copies! image [4])]
                            (swap! processes conj (:process copy))
                            (check-copy! (add-replies copy) card-id webhook-url webhook-paths))))
                      (check-failed-restore! image)
                      (run! #(.waitFor (.destroyForcibly ^Process %)) @processes)
                      (testing "1 to 4 copies answer requests at the same time"
                        (measure-copies! image create!))))
                  (finally
                    (doseq [^Process process @processes]
                      (.waitFor (.destroyForcibly process))))))))))))))

(deftest ^:synchronized blocked-checkpoint-test
  (when (run-here?)
    (testing "an open file and an open socket fail the checkpoint, and the process exits at once and names both"
      (ptu/do-with-private-dir
       (fn [dir]
         (let [file    (io/file dir "still-open.txt")
               _       (spit file "contents")
               process (start-original! (io/file dir "image")
                                        (io/file dir "plugins")
                                        {"MB_JETTY_PORT"   (str (tu/find-free-port))
                                         "MB_DB_TYPE"      "h2"
                                         "MB_DB_IN_MEMORY" "true"})]
           (try
             (let [{:keys [reply send!] :as talk} (ptu/talk-to! process)]
               (reply ptu/boot-timeout-ms)
               (send! (str file))
               (let [{port :port} (reply 10000)]
                 (is (= 1 (wait-for-exit process 60000)))
                 (is (str/includes? (output talk) (str file)))
                 (is (re-find (re-pattern (format "CheckpointOpenSocketException.*\\b%d\\b" port)) (output talk)))))
             (finally
               (.waitFor (.destroyForcibly process))))))))))
