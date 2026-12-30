(ns metabase.server.streaming-response.thread-pool
  (:require
   [metabase.config.core :as config]
   [metabase.util :as u])
  (:import
   (java.util.concurrent Executors ThreadPoolExecutor)))

(set! *warn-on-reflection* true)

(def ^:private ^Long thread-pool-max-size
  (or (config/config-int :mb-async-query-thread-pool-size)
      (config/config-int :mb-jetty-maxthreads)
      50))

(defonce ^:private thread-pool*
  (delay
    (Executors/newFixedThreadPool thread-pool-max-size (u/thread-factory "streaming-response-thread-pool-%d"))))

(defn thread-pool
  "Thread pool for asynchronously running streaming responses."
  ^ThreadPoolExecutor []
  @thread-pool*)

(defn active-thread-count
  "The number of active streaming response threads."
  []
  (.getActiveCount (thread-pool)))

(defn queued-thread-count
  "The number of queued streaming response threads."
  []
  (count (.getQueue (thread-pool))))
