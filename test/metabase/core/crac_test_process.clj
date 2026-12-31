(ns metabase.core.crac-test-process
  "The process [[metabase.core.crac-test]] starts: Metabase and a message queue, made into an image by the launcher in
  .github/crac."
  (:gen-class)
  (:require
   [clojure.edn :as edn]
   [metabase.core.bootstrap :as bootstrap]
   [metabase.core.random-test-util :as random-test-util]
   [metabase.core.suspend-test-process :as process]
   [metabase.mq.core :as mq]
   [metabase.task.core :as task]
   [metabase.util.log :as log])
  (:import
   (java.io FileInputStream)
   (java.net ServerSocket)))

(set! *warn-on-reflection* true)

(defn- reply! [x]
  (.println System/out (str "\n" process/reply-prefix (pr-str x))))

(mq/def-queue! :queue/crac-test {:transactional :try})

(mq/def-listener! :queue/crac-test [messages]
  (reply! {:messages messages}))

(defn -main
  "Start Metabase and reply `:ready`. Then read a line, which is empty or names a file to hold open together with
  a listening socket, whose port is the reply. Publish a message, and make the image.
  Each copy replies with some random numbers, then publishes a message."
  [& _]
  (bootstrap/-main)
  (reply! :ready)
  (let [path   (read-line)
        opened (when (seq path)
                 [(FileInputStream. ^String path) (ServerSocket. 0)])]
    (when-let [[_ socket] opened]
      (reply! {:port (.getLocalPort ^ServerSocket socket)}))
    ;; so that the original leaves the message in the app DB, for each copy to handle
    (task/standby-scheduler!)
    (mq/with-queue :queue/crac-test [queue]
      (mq/put queue "from the original"))
    ;; on the classpath of this process only
    ((requiring-resolve 'metabase-crac.launcher/checkpoint!))
    (reply! {:random (random-test-util/random-numbers)})
    (log/infof "This is copy %d" (:number (edn/read-string (System/getenv "METABASE_CRAC_COPY"))))
    (mq/with-queue :queue/crac-test [queue]
      (mq/put queue "from the copy"))
    @(promise)
    ;; neither may be garbage collected, which would close it
    opened))
