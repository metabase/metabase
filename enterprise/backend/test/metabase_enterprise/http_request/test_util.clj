(ns metabase-enterprise.http-request.test-util
  (:require
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.util.json :as json]
   [ring.adapter.jetty :as jetty])
  (:import
   (clojure.lang MultiFn)
   (org.eclipse.jetty.server Server)))

(set! *warn-on-reflection* true)

(defn response
  "A raw upstream response with `status` and `body`, JSON unless it is a string, as `send!` returns one, with `more`."
  [status body & {:as more}]
  (merge {:status     status
          :headers    {"content-type" "application/json"}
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

(defn do-with-usages
  "Calls `thunk` with a consumer of [[http-request/usages]] and [[http-request/service-usages]] whose one item uses each
  service of `service-names` and, of it, the names of its `kind->names`, such as `{eid {:secrets [\"admin_token\"]}}`."
  [service-names thunk]
  (let [item {:id 1 :name "createTicket"}]
    (.addMethod ^MultiFn http-request/usages ::consumer
                (constantly (update-vals service-names
                                         (fn [kind->names] (update-vals kind->names #(zipmap % (repeat [item])))))))
    (.addMethod ^MultiFn http-request/service-usages ::consumer
                (fn [_consumer entity-ids]
                  (into {} (keep #(when (contains? service-names %) [% [item]])) entity-ids)))
    (try
      (thunk)
      (finally
        (remove-method http-request/usages ::consumer)
        (remove-method http-request/service-usages ::consumer)))))
