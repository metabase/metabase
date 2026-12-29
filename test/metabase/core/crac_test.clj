(ns ^:mb/once metabase.core.crac-test
  "Makes a real image of Metabase, and restores copies of it, with the launcher in .github/crac.
  It runs only if PROCESS_TESTS is `true`. CRAC_JAVA_HOME must then name a JDK with CRaC, such as Azul Zulu 25 with CRaC,
  and the tests' app DB must be H2, or it fails. .github/scripts/crac-tests.sh runs it as CI does."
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
   (java.io File IOException)
   (java.net InetAddress InetSocketAddress ServerSocket)
   (java.nio.file Files Path)
   (java.util.concurrent TimeUnit)))

(set! *warn-on-reflection* true)

(defn- check-if-crac-tests-run []
  (and (ptu/check-if-process-tests-run)
       (is (some? ptu/crac-java-home) "CRAC_JAVA_HOME must name a JDK with CRaC")))

(defn- start-original! ^Process [image plugins-dir env]
  (ptu/start-process! ptu/crac-java-home
                      (list* (str "-XX:CRaCCheckpointTo=" image)
                             "--add-opens" "java.desktop/sun.font=ALL-UNNAMED"
                             (ptu/metabase-args 'metabase.core.crac-test-process ".github/crac/src"))
                      (merge (ptu/metabase-env plugins-dir)
                             {"MB_HTTP_CHANNEL_ALLOWED_NETWORKS" "allow-all"}
                             env)))

(defn- start-copy! ^Process [image settings]
  (ptu/start-process! ptu/crac-java-home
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

(defn- kill! [^Process process]
  (.waitFor (.destroyForcibly process)))

(defn- fail-with-output!
  "Throw an exception with `message` and the output of a process.
  If it is still running, add its thread dump, and kill it."
  [message ^Process process talk & [cause]]
  (let [exit-code (wait-for-exit process 0)
        threads   (when-not exit-code
                    (:out (sh/sh "timeout" "20" (str (io/file ptu/crac-java-home "bin" "jstack")) (str (.pid process)))))]
    (kill! process)
    (throw (ex-info (format "%s (%s). The end of its output:\n%s\n%s"
                            message
                            (if exit-code (str "exit code " exit-code) "it was still running")
                            (output talk)
                            (or threads ""))
                    {:exit-code exit-code}
                    cause))))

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

(defn- healthy? [port]
  (try
    (ptu/listening? port)
    ;; no answer in time, a broken connection, or an error status
    (catch IOException _ false)
    (catch ExceptionInfo _ false)))

(defn- wait-until-healthy! [{:keys [^Process process port number] :as copy}]
  (when-not (= :healthy (u/poll {:thunk       #(cond
                                                 (not (.isAlive process)) :exited
                                                 (healthy? port)          :healthy)
                                 :done?       some?
                                 :timeout-ms  60000
                                 :interval-ms 10}))
    (fail-with-output! (format "Copy %s was not restored" number) process copy)))

(defn- do-with-copy-output!
  "Call `f`. If it throws, throw an exception with the output of `copy` too."
  [{:keys [process number] :as copy} f]
  (try
    (f)
    (catch Exception e
      (fail-with-output! (format "Copy %s failed: %s" number (ex-message e)) process copy e))))

(defn- log-dir [image number]
  (str image "-logs-" number))

(defn- log-file [image number]
  (io/file (log-dir image number) "test-log.json"))

(defn- restore-copy!
  "The last digit of `number`, which names the copy's database and logs, differs among copies that run together."
  [image number]
  (let [port         (tu/find-free-port)
        metrics-port (tu/find-free-port)
        process      (start-copy! image {:number  (mod number 10)
                                         :log-dir (log-dir image number)
                                         :resume  {:web-server {:port port}
                                                   :prometheus {:port metrics-port}
                                                   :app-db     {:mb-db-dbname (str "copy_" number)}}})]
    (merge {:number number, :port port, :metrics-port metrics-port, :process process}
           (ptu/talk-to! process))))

(defn- restore-copies! [image numbers]
  (let [timer  (u/start-timer)
        copies (mapv #(restore-copy! image %) numbers)]
    (try
      (mapv deref (mapv (fn [copy]
                          (future
                            (wait-until-healthy! copy)
                            (assoc copy :restore-ms (u/since-ms timer))))
                        copies))
      (catch Throwable e
        (run! (comp kill! :process) copies)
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

(defn- log-in-and-find-warehouse [port]
  (let [session (ptu/log-in-session port)]
    [session (:id (first (:data (ptu/request port :get "database" {:session session}))))]))

(defn- check-copy!
  [{:keys [number port metrics-port messages]} card-id webhook-url webhook-paths]
  (testing (str "copy " number)
    (let [[session warehouse-id] (log-in-and-find-warehouse port)
          card-name              (str "Marmalade " number)]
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

(defn- report! [line]
  ;; at the level that the test log config lets through to the console
  (log/fatal line)
  (when-let [file (not-empty (System/getenv "CRAC_MEASUREMENTS_FILE"))]
    (spit file (str line "\n") :append true)))

(defn- megabytes [byte-count]
  (quot byte-count (* 1024 1024)))

(defn- free-disk-mb [dir]
  (megabytes (.getUsableSpace (io/file dir))))

(defn- proc-mb [file field]
  (let [[_ kb] (re-find (re-pattern (str "(?m)^" field ":\\s+(\\d+) kB"))
                        ;; `slurp` fails on files in /proc
                        (Files/readString (Path/of file (into-array String []))))]
    (quot (parse-long kb) 1024)))

(defn- available-mb []
  (proc-mb "/proc/meminfo" "MemAvailable"))

(defn- copy-mb
  "The real memory of a copy, with its share of the memory that copies have in common."
  [{:keys [^Process process]}]
  (proc-mb (format "/proc/%d/smaps_rollup" (.pid process)) "Pss"))

(defn- use-copy! [{:keys [port number] :as copy}]
  (do-with-copy-output!
   copy
   (fn []
     (let [[session warehouse-id] (log-in-and-find-warehouse port)]
       (dotimes [_ 20]
         (is (= [[number]] (ptu/query-warehouse port session warehouse-id (str "SELECT " number)))))
       (ptu/create-card! port session warehouse-id (str "Measured " number))
       (ptu/search-names port session "Measured")))))

(defn- report-image! [image checkpoint-ms free-disk-before]
  (report! (format "Suspend and checkpoint: %.0f ms. Image: %d MB. Free disk: %d MB before, %d MB after."
                   checkpoint-ms
                   (megabytes (transduce (map #(.length ^File %)) + (file-seq (io/file image))))
                   free-disk-before
                   (free-disk-mb image)))
  (report! (format "Machine: %d CPUs, %d MB of memory."
                   (.availableProcessors (Runtime/getRuntime))
                   (proc-mb "/proc/meminfo" "MemTotal")))
  (report! (format (str "Each process: `%s`, with no tests loaded. "
                        "Requests to each copy: a login, 20 small queries, a new card, and a search.\n")
                   (str/join " " (filter #(re-find #"^-Xmx|^-Dmb\.run\.mode" %) (ptu/metabase-args "any"))))))

(defn- measure-copies! [image create! copy-count]
  (let [numbers (mapv #(+ (* 10 copy-count) %) (range 1 (inc copy-count)))
        _       (run! #(create! (format "copy_%d TEMPLATE original" %)) numbers)
        before  (available-mb)
        copies  (restore-copies! image numbers)]
    (try
      (let [idle-mb (mapv copy-mb copies)
            _       (run! deref (mapv #(future (use-copy! %)) copies))
            used-mb (mapv copy-mb copies)]
        (report! (format "| %d | %s | %s | %s | %d | %d → %d | %d |"
                         copy-count
                         (str/join ", " (map #(format "%.0f" (:restore-ms %)) copies))
                         (str/join ", " idle-mb)
                         (str/join ", " used-mb)
                         (reduce + used-mb)
                         before (available-mb)
                         (free-disk-mb image))))
      (finally
        (run! (comp kill! :process) copies)))))

(defn- measure-1-to-4-copies! [image create!]
  (report! (str "| Copies | Each answered after (ms) | PSS of each once all had answered (MB) "
                "| PSS of each after the requests (MB) | Sum of those (MB) "
                "| Available memory, which counts reclaimable page cache, before → after (MB) | Free disk (MB) |"))
  (report! "|---|---|---|---|---|---|---|")
  (run! #(measure-copies! image create! %) [1 2 3 4]))

(defn- fail-to-restore! [image settings]
  (let [process (start-copy! image settings)
        talk    (ptu/talk-to! process)]
    (try
      {:exit-code (wait-for-exit process 60000), :output (output talk)}
      (finally
        (kill! process)))))

(defn- check-failed-restore! [image]
  (testing "a copy that cannot resume exits at once, and says why"
    (with-open [server (ServerSocket. 0 1 (InetAddress/getByName "localhost"))]
      (let [result (fail-to-restore! image {:number  3
                                            :log-dir (log-dir image 3)
                                            :resume  {:web-server {:port (.getLocalPort server)}
                                                      :prometheus {:port (tu/find-free-port)}
                                                      :app-db     {:mb-db-dbname "copy_1"}}})]
        (is (= 1 (:exit-code result)))
        (is (str/includes? (:output result) "Address already in use"))))
    (let [result (fail-to-restore! image {:number 17, :log-dir (log-dir image 17)})]
      (is (= 1 (:exit-code result)))
      (is (str/includes? (:output result) "The :number of a copy must be from 1 to 16")))
    (let [result (fail-to-restore! (str image "-missing") {:number 3})]
      (is (not (contains? #{nil 0} (:exit-code result))))
      (is (str/includes? (:output result) (str image "-missing"))))))

(deftest ^:synchronized copies-of-one-image-test
  (when (check-if-crac-tests-run)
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
                      (run! create! ["copy_1 TEMPLATE original" "copy_2 TEMPLATE original"])
                      (let [copies  (restore-copies! image [1 2])
                            _       (swap! processes into (map :process) copies)
                            ;; exit code 137 is also that of a process killed for lack of memory
                            _       (report-image! image checkpoint-ms free-disk-before)
                            copies  (mapv add-replies copies)
                            randoms (map :random copies)]
                        (testing "the copies draw different random numbers"
                          (is (= #{} (into #{} (filter #(apply = (map % randoms))) (keys (first randoms))))))
                        (doseq [copy copies]
                          (do-with-copy-output! copy #(check-copy! copy card-id webhook-url webhook-paths)))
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
                            (do-with-copy-output!
                             copy
                             #(check-copy! (add-replies copy) card-id webhook-url webhook-paths)))))
                      (check-failed-restore! image)
                      (run! kill! @processes)
                      (testing "1 to 4 copies answer requests at the same time"
                        (measure-1-to-4-copies! image create!))))
                  (finally
                    (run! kill! @processes))))))))))))

(deftest ^:synchronized blocked-checkpoint-test
  (when (check-if-crac-tests-run)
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
               (kill! process)))))))))
