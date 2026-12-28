(ns ^:mb/once metabase.core.crac-test
  "Makes a real image of Metabase, and restores copies of it, with the launcher in .github/crac.
  It runs only if CRAC_JAVA_HOME names a JDK with CRaC, such as Azul Zulu 25 with CRaC."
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
   (java.util.concurrent TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private crac-java-home (System/getenv "CRAC_JAVA_HOME"))

(defn- run-here? []
  (and (seq crac-java-home) (ptu/run-here?)))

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
  "All that a process which has exited printed, up to the last 200 lines."
  [{:keys [finished log]}]
  (deref finished 10000 nil)
  (str/join "\n" @log))

(defn- log-measurements!
  "Log what one image and the `copies` of it cost, for whoever tunes the number of copies."
  [image checkpoint-ms copies]
  ;; at the level that the test log config lets through to the console
  (let [megabytes (fn [n] (quot n (* 1024 1024)))]
    (log/fatalf "Image: %d MB, made in %.0f ms"
                (megabytes (transduce (map #(.length ^File %)) + (file-seq (io/file image))))
                checkpoint-ms)
    (doseq [{:keys [^Process process restore-ms]} copies
            :let [[_ pss-kb] (re-find #"Pss:\s+(\d+) kB" (:out (sh/sh "cat" (format "/proc/%d/smaps_rollup" (.pid process)))))]]
      (log/fatalf "Copy: answered after %.0f ms, uses %d MB with its share of the memory that copies have in common"
                  restore-ms (megabytes (* 1024 (parse-long pss-kb)))))))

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
  "Send the result of the card with `card-id` to `url`."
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

(defn- wait-until-healthy! [^Process process port]
  (when-not (u/poll {:thunk       #(or (not (.isAlive process)) (ptu/listening? port))
                     :done?       true?
                     :timeout-ms  60000
                     :interval-ms 10})
    (throw (ex-info "The copy does not answer" {:port port}))))

(defn- log-dir [image number]
  (str image "-logs-" number))

(defn- log-file [image number]
  (io/file (log-dir image number) "test-log.json"))

(defn- restore-copies!
  "Restore one copy per number in `numbers`, all at once, on app DBs named after them. Returns a map for each copy."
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
    (mapv deref (mapv (fn [{:keys [process port] :as copy}]
                        (future
                          (wait-until-healthy! process port)
                          (assoc copy :restore-ms (u/since-ms timer))))
                      copies))))

(defn- handled-message?
  "Whether the exited process that `talk` belongs to handled a message."
  [{:keys [reply]}]
  (try
    (some? (:messages (reply 10000)))
    (catch ExceptionInfo _
      false)))

(defn- add-replies
  "Add to `copy` what it replies with: its `:random` numbers, and the sorted `:messages` that it handles, of which there
  are `message-count`."
  [{:keys [reply] :as copy} message-count]
  (let [replies (vec (repeatedly (inc message-count) #(reply 60000)))]
    (assoc copy
           :random   (some :random replies)
           :messages (sort (mapcat :messages replies)))))

(defn- check-copy!
  "Check that `copy` does the work of a Metabase, and changes nothing that the other copies see."
  [{:keys [number port metrics-port messages]} expected-messages card-id webhook-url webhook-paths]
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
        (is (= expected-messages messages)))
      (testing "metrics are served on a port of its own"
        (is (str/includes? (slurp (format "http://localhost:%d/metrics" metrics-port)) "jvm_threads")))
      (testing "search finds a new card, and none of another copy"
        (ptu/create-card! port session warehouse-id card-name)
        (is (= #{card-name}
               (u/poll {:thunk       #(ptu/search-names port session "Marmalade")
                        :done?       seq
                        :timeout-ms  30000
                        :interval-ms 50})))))))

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
                        _                              (is (= [[0]] (ptu/query-warehouse port session warehouse-id "SELECT 0")))
                        _                              (send-notification! port session card-id (str webhook-url "/original"))
                        timer                          (u/start-timer)]
                    (send! "")
                    (is (= 137 (wait-for-exit original 120000))
                        (output talk))
                    (let [checkpoint-ms     (u/since-ms timer)
                          ;; the original handles its message, or leaves it in the app DB, which each copy has a clone of
                          expected-messages (if (handled-message? talk)
                                              ["from the copy"]
                                              ["from the copy" "from the original"])]
                      (run! create! ["copy_1 TEMPLATE original" "copy_2 TEMPLATE original"])
                      (let [copies  (restore-copies! image [1 2])
                            _       (swap! processes into (map :process) copies)
                            copies  (mapv #(add-replies % (count expected-messages)) copies)
                            randoms (map :random copies)]
                        (testing "the copies draw different random numbers"
                          (is (= {} (into {} (filter (fn [[k v]] (= v (get (second randoms) k)))) (first randoms)))))
                        (doseq [copy copies]
                          (check-copy! copy expected-messages card-id webhook-url webhook-paths))
                        (testing "each copy logs to a file of its own"
                          (is (= [["copy 1"] ["copy 2"]]
                                 (for [number [1 2]]
                                   (->> (slurp (log-file image number))
                                        (re-seq #"This is (copy \d)")
                                        (mapv second))))))
                        (log-measurements! image checkpoint-ms copies)
                        (testing "a copy shuts down as any Metabase does"
                          (let [{:keys [^Process process number]} (first copies)]
                            (.destroy process)
                            (is (some? (wait-for-exit process 60000)))
                            (is (re-find #"Metabase Shutdown COMPLETE(?!, with)" (slurp (log-file image number))))))
                        (testing "and the other one goes on, and still has the fonts that a notification needs"
                          (let [{:keys [port]} (second copies)]
                            (send-notification! port (ptu/log-in-session port) card-id (str webhook-url "/after-exit"))
                            (is (= 1 (count (filter #{"/after-exit"} @webhook-paths))))))
                        (testing "and a new copy can take its place"
                          (create! "copy_4 TEMPLATE original")
                          (let [[copy] (restore-copies! image [4])]
                            (swap! processes conj (:process copy))
                            (check-copy! (add-replies copy (count expected-messages))
                                         expected-messages card-id webhook-url webhook-paths))))
                      (check-failed-restore! image)))
                  (finally
                    (doseq [^Process process @processes]
                      (.waitFor (.destroyForcibly process))))))))))))))

(deftest ^:synchronized blocked-checkpoint-test
  (when (run-here?)
    (testing "a file that is still open fails the checkpoint, and the process exits at once and names the file"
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
               (is (= 1 (wait-for-exit process 60000)))
               (is (str/includes? (output talk) (str file))))
             (finally
               (.waitFor (.destroyForcibly process))))))))))
