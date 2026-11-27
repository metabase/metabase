(ns metabase.analytics.prometheus
  "Namespace for collection metrics with Prometheus. Will set up a registry and a webserver on startup
  if [[prometheus-server-port]] is set to a port number. This can only be set in the environment (by starting with
  `MB_PROMETHEUS_SERVER_PORT` set to a numeric value and not through the web UI due to its sensitivity.

  Api is quite simple: [[setup!]] and [[shutdown!]]. After that you can retrieve metrics from
  http://localhost:<prometheus-server-port>/metrics.

  Declare new metrics in [[metabase.analytics.prometheus.metrics]]."
  (:require
   [clojure.string :as str]
   [iapetos.collector :as collector]
   [iapetos.collector.ring :as collector.ring]
   [iapetos.core :as prometheus]
   [iapetos.registry :as registry]
   [iapetos.registry.collectors :as collectors]
   [jvm-alloc-rate-meter.core :as alloc-rate-meter]
   [jvm-hiccup-meter.core :as hiccup-meter]
   [metabase.analytics-interface.core :as analytics.interface]
   [metabase.analytics.prometheus.metrics :as metrics]
   [metabase.global-system.system :as global-system]
   [metabase.util :as u]
   [metabase.util.i18n :refer [trs]]
   [metabase.util.log :as log]
   [potemkin :as p]
   [potemkin.types :as p.types]
   [ring.adapter.jetty :as ring-jetty])
  (:import
   (com.mchange.v2.c3p0 C3P0Registry PoolBackedDataSource WrapperConnectionPoolDataSource)
   (io.prometheus.client Collector Collector$MetricFamilySamples Collector$MetricFamilySamples$Sample CollectorRegistry
                         GaugeMetricFamily SimpleCollector)
   (io.prometheus.client.exporter.common TextFormat)
   (java.io StringWriter)
   (java.util ArrayList Collections List)
   (org.eclipse.jetty.server Server)))

(set! *warn-on-reflection* true)

;;; Infra:
;; defsetting enables and [[system]] holds the system (webserver and registry)

(p.types/defprotocol+ PrometheusActions
  (stop-web-server [this]))

(p/defrecord+ PrometheusSystem [registry web-server]
  ;; prometheus just runs in the background collecting metrics and serving them from
  ;; localhost:<prometheus-server-port>/metrics. Nothing we need to do but shutdown.
  PrometheusActions
  (stop-web-server [_this]
    (when-let [^Server web-server web-server]
      (.stop web-server))))

(defonce ^:private ^{:doc "Prometheus System for prometheus metrics"} ^PrometheusSystem system nil)

(declare setup-metrics! start-web-server!)

(defn- make-prometheus-system
  "Takes a port (zero for a random port in test) and a registry name and returns a [[PrometheusSystem]] with a registry
  serving metrics from that port."
  [port registry-name]
  (try
    (let [registry   (setup-metrics! registry-name)
          web-server (when port (start-web-server! port registry))]
      (->PrometheusSystem registry web-server))
    (catch Exception e
      (throw (ex-info (trs "Failed to initialize Prometheus on port {0}" port)
                      {:port port}
                      e)))))

;;; Collectors

(defn- c3p0-stats
  "Takes `raw-stats` from [[connection-pool-info]] and groups by each property type rather than each database.
  {\"metabase-postgres-app-db\" {:numConnections 15,
                                 :numIdleConnections 15,
                                 :numBusyConnections 0,
                                 :minPoolSize 1,
                                 :maxPoolSize 15},
   \"db-2-postgres-clean\" {:numConnections 2,
                            :numIdleConnections 2,
                            :numBusyConnections 0,
                            :minPoolSize 1,
                            :maxPoolSize 15}}
  Becomes {:numConnections [{:name :numConnections,
                             :value 15.0, ;; values are all doubles
                             :timestamp 1662563931039,
                             :label \"metabase-postgres-app-db\"}
                            {:name :numConnections,
                             :value 2.0,
                             :timestamp 1662563931039,
                             :label \"db-2-postgres-clean\"}]
          ...}"
  [raw-stats]
  (let [now    (.toEpochMilli (java.time.Instant/now))
        sample (fn sample [[db-label k v]]
                 {:name      k
                  :value     (double v)
                  :timestamp now
                  :label     db-label})]
    (->> raw-stats
         (mapcat (fn [[db-label values]]
                   (map (fn [[k v]] [db-label k v]) values)))
         (map sample)
         (group-by :name))))

(defn- stats->prometheus
  "Create an ArrayList of GaugeMetricFamily objects containing measurements from the c3p0 stats. Stats are grouped by
  the property and the database information is attached as a label to multiple measurements of `:numConnections`."
  [stats]
  (let [arr (ArrayList. (count stats))]
    (doseq [[raw-label measurements] stats]
      (if-let [{gauge-label :label desc :description} (metrics/c3p0-gauges raw-label)]
        (let [gauge (GaugeMetricFamily.
                     ^String gauge-label
                     ^String desc
                     ^List metrics/c3p0-gauge-labels)]
          (doseq [m measurements]
            (.addMetric gauge (List/of (:label m)) (:value m)))
          (.add arr gauge))
        (log/warnf "Unrecognized measurement %s in prometheus stats" raw-label)))
    arr))

(defn- pool-stats
  "The stats for one c3p0 pool, read with its default-user getters."
  [^PoolBackedDataSource pool]
  ;; The pool-size bounds live on the wrapped ConnectionPoolDataSource, not on the pool itself.
  (let [cpds (.getConnectionPoolDataSource pool)]
    (cond-> {:numConnections                        (.getNumConnections pool)
             :numIdleConnections                    (.getNumIdleConnections pool)
             :numBusyConnections                    (.getNumBusyConnections pool)
             :numThreadsAwaitingCheckoutDefaultUser (.getNumThreadsAwaitingCheckoutDefaultUser pool)}
      (instance? WrapperConnectionPoolDataSource cpds)
      (assoc :minPoolSize (.getMinPoolSize ^WrapperConnectionPoolDataSource cpds)
             :maxPoolSize (.getMaxPoolSize ^WrapperConnectionPoolDataSource cpds)))))

(defn connection-pool-info
  "Builds a map of info about the current c3p0 connection pools managed by this Metabase instance: every unclosed pool
  of every kind (warehouse, application, Quartz, semantic search), keyed by pool name (the c3p0 `dataSourceName`). A
  pool closed while this runs is skipped for this call and logged at debug."
  []
  ;; Read the stats from the pool objects, never through their JMX MBeans. A JMX attribute read locks the MBean and
  ;; then the pool, while pool construction locks the pool and then the MBean (its property-change listener), so a
  ;; scrape that overlapped a pool build deadlocked: https://github.com/swaldman/c3p0/issues/95. Reading the pool
  ;; directly takes the pool's own monitors in the same order construction does, so the cycle cannot form; a scrape
  ;; only waits while that one pool is mid-construction. `getPooledDataSources` returns a copy made under the
  ;; registry lock, which is released before any pool is touched.
  (into {}
        (keep (fn [pool]
                (when (instance? PoolBackedDataSource pool)
                  (let [^PoolBackedDataSource pool pool]
                    (try
                      [(.getDataSourceName pool) (pool-stats pool)]
                      (catch Exception e
                        (log/debugf e "Skipping c3p0 pool %s in this scrape" (.getDataSourceName pool))
                        nil))))))
        (C3P0Registry/getPooledDataSources)))

(def ^:private c3p0-collector
  "c3p0 collector delay"
  (letfn [(collect-metrics []
            (-> (connection-pool-info)
                c3p0-stats
                stats->prometheus))]
    (delay
      (collector/named
       {:name "c3p0-stats"
        :namespace "metabase_database"}
       (proxy [Collector] []
         (collect
           ([] (collect-metrics))
           ([_sampleNameFilter] (collect-metrics))))))))

(defmulti pull-collector
  "Declare a collect-time metric refresher. Each implementation returns a map of:

    `:min-interval-s` -- run no more often than once every this many seconds
    `:f`              -- a 0-arg function that refreshes one or more metrics declared in
                         [[metabase.analytics.prometheus.metrics]] by making whatever update calls it wants
                         (e.g. [[metabase.analytics-interface.core/set-gauge!]] or [[inc!]], for any number of metrics)

  The dispatch value is any unique keyword identifying the collector. Implementations are run by
  [[product-pull-collectors]] on each scrape (throttled by min-interval-s)."
  {:arglists '([id])}
  identity)

(defonce ^:private pull-collector-next-runs
  ;; id -> when the collector's function may run next, a [[u/deadline-in]] deadline set from its :min-interval-s
  (atom {}))

(def ^:private product-pull-collectors
  "Registered collector that runs the [[pull-collector]] implementations at scrape time, each throttled to
  its own `:min-interval-s`. A throwing function is skipped without failing the scrape."
  (letfn [(run-all! []
            (doseq [id (keys (methods pull-collector))]
              (try
                (let [{:keys [min-interval-s f]} (pull-collector id)]
                  (when (u/deadline-passed? (get @pull-collector-next-runs id))
                    (swap! pull-collector-next-runs assoc id (u/deadline-in (* 1000 min-interval-s)))
                    (f)))
                (catch Throwable e
                  (log/warn "Error running pull collector" id (ex-message e)))))
            [])]
    (delay
      (collector/named
       {:name      "metabase_application_pull"
        :namespace "metabase"}
       (proxy [Collector] []
         (collect
           ([] (run-all!))
           ([_sampleNameFilter] (run-all!))))))))

(defmulti known-labels
  "Implement this for a given metric to initialize it for the given set of label values."
  {:arglists '([metric]), :added "0.52.0"}
  identity)

(defmulti initial-value
  "Implement this for a given metric to have non-zero initial values for the given set of label values."
  {:arglists '([metric labels]), :added "0.52.0"}
  (fn [metric _labels]
    metric))

(defmethod initial-value :default [_ _] 0)

(defn- initial-labelled-metric-values []
  (for [metric (keys (methods known-labels))
        labels (known-labels metric)]
    {:metric metric
     :labels labels
     :value  (initial-value metric labels)}))

(defn- qualified-vals
  [m]
  (update-vals m (fn [v] (cond
                           (map? v) (qualified-vals v)
                           (keyword? v) (u/qualified-name v)
                           :else v))))

(def ^:private jvm-hiccup-thread (atom nil))
(def ^:private jvm-alloc-rate-thread (atom nil))

(defn- setup-metrics!
  "Instrument the application. Conditionally done when some setting is set. If [[prometheus-server-port]] is not set it
  will throw."
  [registry-name]
  (log/info "Starting prometheus metrics collector")
  (let [registry (prometheus/collector-registry registry-name)
        registry (apply prometheus/register
                        (collector.ring/initialize registry)
                        (concat (metrics/collectors)
                                [@c3p0-collector
                                 @product-pull-collectors]))]
    (when @jvm-hiccup-thread (@jvm-hiccup-thread))
    (reset! jvm-hiccup-thread
            (hiccup-meter/start-hiccup-meter
             #(some-> (:registry system) (prometheus/observe :metabase_application/jvm_hiccups (/ % 1e6)))))
    (when @jvm-alloc-rate-thread (@jvm-alloc-rate-thread))
    (reset! jvm-alloc-rate-thread
            (alloc-rate-meter/start-alloc-rate-meter
             #(some-> (:registry system) (prometheus/observe :metabase_application/jvm_allocation_rate %))))
    registry))

(defn- without-created-sample
  "`family` without its `<name>_created` sample. The Prometheus client adds one to each counter, histogram and summary
  series, holding the time the series started; we don't use it, and it would add one stored series for each of them."
  ^Collector$MetricFamilySamples [^Collector$MetricFamilySamples family]
  (let [created (str (.name family) "_created")]
    (Collector$MetricFamilySamples. (.name family)
                                    (.unit family)
                                    (.type family)
                                    (.help family)
                                    ^List (into [] (remove #(= created (.name ^Collector$MetricFamilySamples$Sample %)))
                                                (.samples family)))))

(defn- metrics-text
  "The metrics of `registry` in the Prometheus text format (version 0.0.4), without `_created` samples."
  ^String [registry]
  (let [families (->> (.metricFamilySamples ^CollectorRegistry (registry/raw registry))
                      enumeration-seq
                      (mapv without-created-sample))]
    (with-open [out (StringWriter.)]
      (TextFormat/write004 out (Collections/enumeration families))
      (str out))))

(defn- wrap-metrics-endpoint
  "Serve the metrics of `registry` at `/metrics`, and pass other requests to `handler`."
  [handler registry]
  (fn [{:keys [uri request-method] :as request}]
    (cond
      (not= uri "/metrics")       (handler request)
      (not= request-method :get) {:status 405}
      :else                      {:status  200
                                  :headers {"Content-Type" TextFormat/CONTENT_TYPE_004}
                                  :body    (metrics-text registry)})))

(defn- start-web-server!
  "Start the prometheus web-server. If [[prometheus-server-port]] is not set it will throw."
  [port registry]
  (log/infof "Starting prometheus metrics web-server on port %s" (str port))
  (when-not port
    (throw (ex-info (trs "Attempting to set up prometheus metrics web-server with no web-server port provided")
                    {})))
  (ring-jetty/run-jetty (-> (constantly {:status 200})
                            (collector.ring/wrap-instrumentation registry)
                            (wrap-metrics-endpoint registry))
                        {:join?       false
                         :port        port
                         :max-threads 8}))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;; Public API: call [[setup!]] once, call [[shutdown!]] on shutdown

(defn- parse
  [x]
  (when-not (str/blank? x)
    (let [value (parse-long x)]
      (when-not value
        (log/warn "MB_PROMETHEUS_SERVER_PORT had a value but did not parse to an integer"))
      value)))

(declare install-real-reporter!)

(defn- stop-system!
  "Stop `sys`: the JVM meters, its web server and its registry, and clear the `system` var."
  [^PrometheusSystem sys]
  ;; cleared even when the stop fails, so a later [[setup!]] can start a new system
  (try
    ;; each meter is stopped on its own, so one that fails to stop stops neither the other nor the server
    ;; Its stopper is taken out first, so a later start, which calls any stopper left over, cannot call a failing one.
    (doseq [meter [jvm-hiccup-thread jvm-alloc-rate-thread]
            :let  [[stop-meter] (reset-vals! meter nil)]
            :when stop-meter]
      (try
        (stop-meter)
        (catch Exception e
          (log/warnf "Error stopping a JVM meter: %s" (ex-message e)))))
    (try
      (stop-web-server sys)
      (prometheus/clear (.-registry sys))
      (log/info "Prometheus web-server shut down")
      (catch Exception e
        (log/warnf "Error stopping prometheus web-server: %s" (ex-message e))))
    (finally
      (alter-var-root #'system (constantly nil)))))

(defn- start-system!
  "Start a Prometheus system on `port`, set the `system` var to it, and return it.
  If installing the reporter fails, stops the system again and rethrows."
  [port]
  (let [sys (make-prometheus-system port "metabase-registry")]
    (try
      (install-real-reporter!)
      (catch Throwable e
        (stop-system! sys)
        (throw e)))
    ;; set last: a concurrent [[setup!]] skips the start when it finds the var set, so setting it earlier would let that
    ;; call return before a start that then fails
    (alter-var-root #'system (constantly sys))
    sys))

;; The running system, as a global-system component, so halting the system stops it too.
;; Readers still use the `system` var, which the component's start and stop set, so tests can redefine it.
(def ^:private system-component
  (global-system/mutable-component-handle ::system (constantly nil)))

(defn setup!
  "Start the prometheus metric collector and web-server. Port is optional, read from `MB_PROMETHEUS_SERVER_PORT`"
  ([] (setup! (parse (System/getenv "MB_PROMETHEUS_SERVER_PORT"))))
  ([port]
   (when (not system)
     (when-not port
       (log/info "Running prometheus metrics without a webserver"))
     (global-system/start! system-component #(start-system! port) #(stop-system! %))
     nil)))

(defn observe-initial-values
  "Observe initial values. Some values need a baseline otherwise their first observed value won't register as a
  deviation from that baseline. See #52834. It's possible that before setting these baselines, some of these values
  will be observed. Most initial values are 0 and `(inc r m ls 0)` is a no-op as to the value, but ensures the metric
  will be scraped. Search engine uses a bit field 1 or 0 for active and default. But this is the only place these are
  observed so it's not a double inc."
  []
  (let [registry (:registry system)]
    (if-not registry
      (log/warn "Observe initial values called without initializing registry")
      (doseq [{:keys [metric labels value]} (initial-labelled-metric-values)]
        (prometheus/inc registry metric (qualified-vals labels) value)))))

(defn shutdown!
  "Stop the prometheus metrics web-server if it is running. Halting the global system stops it too."
  []
  (global-system/stop! system-component)
  nil)

;; Threads still working during shutdown, like notification sends, call these after [[shutdown!]] drops the registry.
(defn observe!
  "Call iapetos.core/observe on the metric in the global registry.
   Does nothing when no registry is set up, as after [[shutdown!]].

  Should be used with histograms and summaries."
  ([metric] (observe! metric nil 1))
  ([metric labels-or-amount]
   (if (number? labels-or-amount)
     (observe! metric nil labels-or-amount)
     (observe! metric labels-or-amount 1)))
  ([metric labels amount]
   (when-let [registry (:registry system)]
     (prometheus/observe registry metric (qualified-vals labels) amount))))

(defn inc!
  "Call iapetos.core/inc on the metric in the global registry.
   Does nothing when no registry is set up, as after [[shutdown!]]."
  ([metric] (inc! metric nil 1))
  ([metric labels-or-amount]
   (if (number? labels-or-amount)
     (inc! metric nil labels-or-amount)
     (inc! metric labels-or-amount 1)))
  ([metric labels amount]
   (when-let [registry (:registry system)]
     (prometheus/inc registry metric (qualified-vals labels) amount))))

(defn dec!
  "Call iapetos.core/dec on the metric in the global registry.
   Does nothing when no registry is set up, as after [[shutdown!]].

  Should be used for gauge metrics."
  ([metric] (dec! metric nil 1))
  ([metric labels-or-amount]
   (if (number? labels-or-amount)
     (dec! metric nil labels-or-amount)
     (dec! metric labels-or-amount 1)))
  ([metric labels amount]
   (when-let [registry (:registry system)]
     (prometheus/dec registry metric (qualified-vals labels) amount))))

(defn set!
  "Call iapetos.core/set on the metric in the global registry.
   Does nothing when no registry is set up, as after [[shutdown!]]."
  ([metric amount]
   (assert (not (seq? amount)) "Cannot only provide labels")
   ;; Escape var to avoid confusing it with the special form of the same name.
   (#'set! metric nil amount))
  ([metric labels amount]
   (when-let [registry (:registry system)]
     (prometheus/set registry metric (qualified-vals labels) amount))))

(defn clear!
  "Call Collector.clear() on given metric.
   Does nothing when no registry is set up, as after [[shutdown!]]."
  [metric]
  ;; never sets a registry up, which after shutdown would restart what it stopped
  (when-let [registry (:registry system)]
    (let [registered (.-collectors ^iapetos.registry.IapetosRegistry registry)]
      (.clear ^SimpleCollector (:raw (collectors/lookup registered metric nil))))))

(def ^:private real-reporter
  "A real analytics.interface/Reporter that reports here"
  (reify analytics.interface/Reporter
    (-inc! [_ metric labels amount]
      (inc! metric labels amount))
    (-dec-gauge! [_ metric labels amount]
      (dec! metric labels amount))
    (-set-gauge! [_ metric labels amount]
      ;; set! in first position hits the special form
      (metabase.analytics.prometheus/set! metric labels amount))
    (-observe! [_ metric labels amount]
      (observe! metric labels amount))
    (-clear! [_ metric]
      (clear! metric))))

(defn- install-real-reporter!
  "Called after setup to wire up the real reporter"
  []
  (log/info "Installing real prometheus reporter")
  (analytics.interface/set-reporter! real-reporter))

(comment
  ;; want to see what's in the registry?
  (require 'iapetos.export)
  (spit "metrics" (iapetos.export/text-format (:registry system)))

  ;; See all metrics that match a given prefix:
  ; (filter #(.startsWith % "metabase_search_") (clojure.string/split-lines (iapetos.export/text-format (:registry system))))

  ;; need to restart the server to see the metrics? use:
  (shutdown!)

  ;; get the value of a metric:
  (prometheus/value (:registry system) :metabase-gsheets/connection-creation-began)

  ;; w/ a label:
  (prometheus/value (:registry system) :metabase-gsheets/connection-creation-error [[:reason "timeout"]]))
