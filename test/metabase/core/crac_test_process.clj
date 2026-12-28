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
   [metabase.util.log :as log])
  (:import
   (java.io FileInputStream)))

(set! *warn-on-reflection* true)

(defn- reply! [x]
  (.println System/out (str "\n" process/reply-prefix (pr-str x))))

(mq/def-queue! :queue/crac-test {:transactional :try})

(mq/def-listener! :queue/crac-test [messages]
  (reply! {:messages messages}))

(defn -main
  "Start Metabase and reply `:ready`. Then read a line, which is empty or names a file to hold open, publish a
  message, and make the image. Each copy replies with some random numbers, then publishes a message."
  [& _]
  (bootstrap/-main)
  (reply! :ready)
  (let [path   (read-line)
        stream (when (seq path)
                 (FileInputStream. ^String path))]
    ;; the original handles this before it becomes an image, or leaves it in the app DB for each copy
    (mq/with-queue :queue/crac-test [queue]
      (mq/put queue "from the original"))
    ;; on the classpath of this process only
    ((requiring-resolve 'metabase-crac.launcher/checkpoint!))
    (reply! {:random (random-test-util/random-numbers)})
    (log/infof "This is copy %d" (:number (edn/read-string (System/getenv "METABASE_CRAC_COPY"))))
    (mq/with-queue :queue/crac-test [queue]
      (mq/put queue "from the copy"))
    @(promise)
    ;; the stream must not be garbage collected, which would close the file
    stream))
