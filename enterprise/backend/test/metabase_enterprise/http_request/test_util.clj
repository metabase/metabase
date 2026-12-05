(ns metabase-enterprise.http-request.test-util
  (:require
   [ring.adapter.jetty :as jetty])
  (:import
   (org.eclipse.jetty.server Server)))

(set! *warn-on-reflection* true)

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
