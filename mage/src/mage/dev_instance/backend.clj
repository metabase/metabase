(ns mage.dev-instance.backend
  "The backend component of a dev instance: a Metabase backend started from source, with an nREPL server."
  (:require
   [babashka.fs :as fs]
   [babashka.http-client :as http]
   [clojure.string :as str]
   [mage.dev-instance.ports :as ports]
   [mage.dev-instance.process :as process]))

(set! *warn-on-reflection* true)

(def ^:private component-name "backend")

(defn- slot-ports [settings]
  {:jetty (ports/port settings :jetty)
   :nrepl (ports/port settings :nrepl)})

(defn- backend-ports
  [settings]
  (or (ports/claimed settings component-name)
      (slot-ports settings)))

(defn- configure
  [settings]
  (let [{:keys [jetty nrepl] :as claimed} (slot-ports settings)
        settings                          (ports/claim settings component-name claimed)
        env                               (:env settings)]
    (assoc settings :env (merge {"MB_JETTY_HOST" "127.0.0.1"
                                 "MB_ENABLE_TEST_ENDPOINTS" "true"
                                 "MB_DANGEROUS_UNSAFE_ENABLE_TESTING_H2_CONNECTIONS_DO_NOT_ENABLE" "true"}
                                (when-not (get env "MB_DB_TYPE")
                                  {"MB_DB_TYPE" "h2"
                                   "MB_DB_FILE" (str (fs/path (:dir settings) "h2" "metabase"))})
                                env
                                {"MB_JETTY_PORT" (str jetty)
                                 "NREPL_PORT"    (str nrepl)}))))

(def ^:private frontend-only-variables
  #{"MB_FRONTEND_DEV_HOST" "MB_TEST_CUSTOM_DOMAINS"})

(defn- argv
  [settings]
  (into ["clojure"]
        cat
        [(when-let [heap-option (process/jvm-heap-option settings)]
           [(str "-J" heap-option)])
         [(str "-M:dev:dev-start:drivers:drivers-dev" (when (= "ee" (:edition settings)) ":ee:ee-dev"))
          "-p" (str (:nrepl (backend-ports settings)))]]))

(defn- health-url [settings]
  (str "http://localhost:" (:jetty (backend-ports settings)) "/api/health"))

(defn- ready?
  [{:keys [settings]}]
  (process/ensure-running settings component-name)
  (try
    (= 200 (:status (http/get (health-url settings) {:throw false :timeout 5000})))
    (catch Exception _
      false)))

(defn- stop!
  [{:keys [settings]}]
  (process/stop! settings component-name)
  (let [file (fs/path (:root settings) ".nrepl-port")]
    (when (and (fs/exists? file)
               (= (str (:nrepl (backend-ports settings))) (str/trim (slurp (str file)))))
      (fs/delete file))))

(defn component
  "The backend component. `overrides` replaces keys of the component; a test passes `:argv`, a function of the
  settings that returns a command to run in place of the backend."
  ([] (component nil))
  ([overrides]
   (let [base (process/component (merge {:name       component-name
                                         :argv       argv
                                         :reads-env? (complement frontend-only-variables)
                                         :configure  configure
                                         :stop       stop!
                                         :ready?     ready?
                                         :options    [(process/skip-option component-name)]}
                                        overrides))]
     (assoc base :status (fn [{:keys [settings] :as ctx}]
                           (let [{:keys [jetty nrepl]} (backend-ports settings)]
                             (assoc ((:status base) ctx)
                                    :port       jetty
                                    :nrepl-port nrepl
                                    :url        (str "http://localhost:" jetty))))))))
