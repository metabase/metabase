(ns dev.debug-qp
  "Debug QP stuff as follows:

    ;; start Portal if you have not done so already. Open http://localhost:1337 in your browser
    (dev.debug-qp/start-portal!)

    ;; run a query with debugging enabled
    (binding [metabase.query-processor.debug/*debug* true]
      (metabase.query-processor/process-query query))"
  (:require
   [clojure.java.io :as io]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [portal.api]))

;; tests are in [[dev.debug-qp-test]] (in `./dev/test/dev` dir)

(defn pprint-sql
  "Pretty print a SQL string."
  ([sql]
   (pprint-sql (mdb/db-type) sql))
  ([driver sql]
   (println (driver/prettify-native-form driver sql))))

(defonce ^:private portal (atom nil))

(defn- portal-setup
  "Do setup after Portal has started, e.g. loading the custom viewers in [[dev.debug-qp.viewers]]. This is supposed to
  be done automatically on start, but you can call this function to reload them if needed."
  []
  (portal.api/eval-str
   (slurp (io/resource "dev/debug_qp/viewers.cljs"))))

(def ^:private default-portal-config
  {:port    1337
   :on-load #'portal-setup})

(defn stop-portal! []
  (when @portal
    (portal.api/stop)
    (remove-tap #'portal.api/submit)
    (reset! portal nil)))

(defn start-portal!
  ([]
   (start-portal! nil))

  ([config]
   (let [config (merge default-portal-config config)]
     (stop-portal!)
     (reset! portal (portal.api/start config))
     (add-tap #'portal.api/submit)
     (printf "Started Portal on port %d.\n" (:port config)))))
