(ns metabase-enterprise.http-request.test-util
  (:require
   [metabase.util.json :as json]
   [ring.adapter.jetty :as jetty])
  (:import
   (clojure.lang ExceptionInfo)
   (org.eclipse.jetty.server Server)))

(set! *warn-on-reflection* true)

(defn thrown
  "The ex-data of what `thunk` throws, with its `:message`, or nil when it returns."
  [thunk]
  (try
    (thunk)
    nil
    (catch ExceptionInfo e
      (assoc (ex-data e) :message (ex-message e)))))

(defn response
  "A raw upstream response with `status` and `body`, JSON unless it is a string, as `send!` returns one, with `more`."
  [status body & {:as more}]
  (merge {:status     status
          :headers    {"Content-Type" "application/json"}
          :body-bytes (.getBytes ^String (if (string? body) body (json/encode body)) "UTF-8")
          :truncated? false}
         more))

(defn do-with-server
  "Calls `f` with the base URL of a local server that answers with `handler`, and an atom of the requests it got."
  [handler f]
  (let [requests       (atom [])
        ;; 127.0.0.1 alone, in the bind and the URL: macOS can hand a server bound to every address a port another
        ;; process listens on at 127.0.0.1, and that process then gets each request to localhost on it
        ^Server server (jetty/run-jetty (fn [req]
                                          (swap! requests conj (update req :body slurp))
                                          (handler req))
                                        {:host "127.0.0.1" :port 0 :join? false})]
    (try
      (f (str "http://127.0.0.1:" (.. server getURI getPort)) requests)
      (finally
        (.stop server)))))
