(ns metabase.server.instance
  "Code related to configuring, starting, and stopping the Metabase Jetty web server."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.api.macros :as api.macros]
   [metabase.config.core :as config]
   [metabase.global-system.system :as system]
   [metabase.server.protocols :as server.protocols]
   [metabase.server.statistics-handler :as statistics-handler]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [ring.adapter.jetty :as ring-jetty]
   [ring.util.jakarta.servlet :as servlet])
  (:import
   (jakarta.servlet AsyncContext)
   (jakarta.servlet.http HttpServletRequest HttpServletResponse)
   (java.util.concurrent TimeoutException)
   (org.eclipse.jetty.ee9.nested Request)
   (org.eclipse.jetty.ee9.servlet ServletContextHandler ServletHandler)
   (org.eclipse.jetty.server Server)))

(set! *warn-on-reflection* true)

(defn- jetty-ssl-config []
  (m/filter-vals
   some?
   {:ssl-port        (config/config-int :mb-jetty-ssl-port)
    :keystore        (config/config-str :mb-jetty-ssl-keystore)
    :key-password    (config/config-str :mb-jetty-ssl-keystore-password)
    :truststore      (config/config-str :mb-jetty-ssl-truststore)
    :trust-password  (config/config-str :mb-jetty-ssl-truststore-password)
    :client-auth     (when (config/config-bool :mb-jetty-ssl-client-auth)
                       :need)
    :sni-host-check? (when (config/config-bool :mb-jetty-skip-sni)
                       false)}))

(mu/defn- jetty-config :- :map
  []
  (cond-> (m/filter-vals
           some?
           {:port          (config/config-int :mb-jetty-port)
            :host          (config/config-str :mb-jetty-host)
            :max-threads   (config/config-int :mb-jetty-maxthreads)
            :min-threads   (config/config-int :mb-jetty-minthreads)
            :max-queued    (config/config-int :mb-jetty-maxqueued)
            :max-idle-time (config/config-int :mb-jetty-maxidletime)
            :stop-timeout  (config/config-int :mb-jetty-stop-timeout)
            :send-server-version? false})
    (config/config-int :mb-jetty-request-header-size) (assoc :request-header-size (config/config-int
                                                                                   :mb-jetty-request-header-size))
    (config/config-str :mb-jetty-daemon) (assoc :daemon? (config/config-bool :mb-jetty-daemon))
    (config/config-str :mb-jetty-ssl)    (-> (assoc :ssl? true)
                                             (merge (jetty-ssl-config)))))

(defn- log-config [jetty-config]
  (log/info "Launching Embedded Jetty Webserver with config:"
            (pr-str (m/filter-keys
                     #(not (str/includes? % "password"))
                     jetty-config))))

;; The running Jetty server, or nil. Started by [[start-web-server!]] and stopped with the global system.
(def ^:private server-component
  (system/mutable-component-handle ::server (constantly nil)))

(defn instance
  "*THE* instance of our Jetty web server, if there currently is one."
  ^Server []
  @server-component)

(defn server-port
  "Return the actual port the running Jetty server is listening on. Useful when the server was started with port 0
  (OS-assigned random port). Returns `nil` if no server is running."
  []
  (when-let [^Server server (instance)]
    (.. server getURI getPort)))

(defn- async-proxy-handler ^ServletHandler [handler timeout]
  (proxy [ServletHandler] []
    (doHandle [_ ^Request base-request ^HttpServletRequest request ^HttpServletResponse response]
      (let [^AsyncContext context (doto (.startAsync request)
                                    (.setTimeout timeout))
            request-map           (servlet/build-request-map request)
            raise                 (fn raise [^Throwable e]
                                    (log/errorf "Unexpected exception in endpoint: %s" (ex-message e))
                                    (try
                                      (.sendError response 500 (.getMessage e))
                                      (catch Throwable e
                                        (log/errorf "Unexpected exception writing error response: %s" (ex-message e))))
                                    (.complete context))]
        (try
          (handler
           request-map
           (fn [response-map]
             (server.protocols/respond (:body response-map) {:request       request
                                                             :request-map   request-map
                                                             :async-context context
                                                             :response      response
                                                             :response-map  response-map}))
           raise)
          (catch Throwable e
            (log/errorf "Unexpected Exception in API request handler: %s" (ex-message e))
            (raise e))
          (finally
            (.setHandled base-request true)))))))

(mu/defn create-server
  "Create a new async Jetty server with `handler` and `options`. Handy for creating the real Metabase web server, and
  creating one-off web servers for tests and REPL usage."
  ^Server [handler :- ::api.macros/handler
           options :- [:maybe [:map {:closed true}
                               [:port                 {:optional true} :int]
                               [:host                 {:optional true} :string]
                               [:max-threads          {:optional true} :int]
                               [:min-threads          {:optional true} :int]
                               [:max-queued           {:optional true} :int]
                               [:max-idle-time        {:optional true} :int]
                               [:send-server-version? {:optional true} :boolean]
                               [:request-header-size  {:optional true} :int]
                               [:daemon?              {:optional true} :boolean]
                               [:ssl?                 {:optional true} :boolean]
                               [:ssl-port             {:optional true} :int]
                               [:keystore             {:optional true} :string]
                               [:key-password         {:optional true} :string]
                               [:truststore           {:optional true} :string]
                               [:trust-password       {:optional true} :string]
                               [:client-auth          {:optional true} :keyword]
                               [:sni-host-check?      {:optional true} :boolean]
                               [:join?                {:optional true} :boolean]
                               [:stop-timeout         {:optional true} :int]]]]
  ;; if any API endpoint functions aren't at the very least returning a channel to fetch the results later after 10
  ;; minutes we're in serious trouble. (Almost everything 'slow' should be returning a channel before then, but
  ;; some things like CSV downloads don't currently return channels at this time)
  (let [timeout         (config/config-int :mb-jetty-async-response-timeout)
        handler         (async-proxy-handler handler timeout)
        servlet-handler (doto (ServletContextHandler.)
                          (.setAllowNullPathInfo true)
                          (.insertHandler (statistics-handler/new-handler))
                          (.setServletHandler handler))]
    (doto ^Server (#'ring-jetty/create-server (-> options (dissoc :stop-timeout) (assoc :async? true)))
      (.setHandler servlet-handler)
      ;; on stop, Jetty stops accepting connections and waits up to this many milliseconds for responses still being
      ;; written, including those sent later from another thread; at 0, Jetty's default, stopping cuts them off
      (.setStopTimeout (:stop-timeout options 0)))))

(defn- stop-server!
  "Stop `server`, letting the requests in flight finish within its stop timeout.
  A stop that only outlasts the timeout logs a warning and returns nil; any other failure to stop throws."
  [^Server server]
  (log/info "Shutting Down Embedded Jetty Webserver")
  (try
    (.stop server)
    ;; Jetty stops the server, then throws when requests outlasted the stop timeout; cutting them off is the intent
    (catch TimeoutException e
      (log/warnf "Stopped the web server with requests still running after %d ms, which were cut off"
                 (.getStopTimeout server))
      ;; Jetty attaches any other failure to stop, such as a handler's, as a suppressed exception; those fail the step
      (when (seq (.getSuppressed e))
        (throw e)))))

(mu/defn start-web-server!
  "Start the embedded Jetty web server, on `:port` of the settings if a [[system/resume!]] starts it again with one,
  and otherwise as the environment configures it. Returns `:started` if a new server was started; `nil` if there was already a
  running server.

    (let [server-routes (metabase.server.core/make-routes
                         {:api        #'metabase.api-routes.core/routes
                          :auth       #'metabase.sso.auth-wrapper/routes
                          :oauth      #'metabase.oauth-server.api/oauth-routes
                          :well-known #'metabase.oauth-server.api/well-known-routes})
          handler       (metabase.server.core/make-handler server-routes #'metabase.mcp.http-handler/options)]
        (metabase.server.core/start-web-server! handler))"
  [handler :- ::api.macros/handler]
  (let [start (fn [settings]
                ;; NOTE: we always start jetty w/ join=false so we can start the server first then do init in the
                ;; background. Don't JOIN yet -- we're doing other init in the background; we can join later
                (let [config     (merge (jetty-config) (select-keys settings [:port]))
                      new-server (create-server handler config)]
                  (log-config config)
                  (try
                    (.start new-server)
                    (catch Throwable e
                      ;; not yet the instance, so nothing else would stop what part of it started
                      (try
                        (.stop new-server)
                        (catch Throwable stop-e
                          (.addSuppressed e stop-e)))
                      (throw e)))
                  new-server))
        [_server started?]
        (system/start! server-component
                       #(start nil)
                       stop-server!
                       {:resume (fn [_stopped-server settings] (start settings))})]
    (when started?
      :started)))

(defn stop-web-server!
  "Stop the embedded Jetty web server. Returns `:stopped` if a server was stopped, `nil` if there was nothing to stop."
  []
  (when (system/stop! server-component)
    :stopped))
