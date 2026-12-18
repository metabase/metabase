(ns metabase-enterprise.metabot.doctor.tools.instance
  "The doctor tool that reads this Metabase instance as a whole: `instance_status`. Its output holds the version, the
  hosting, the plan, the names of the token features that are on (never the token), the time zone of the server and
  the type of the application database (never its connection details). On a self-hosted instance, it also holds the
  facts that a bug report holds about the server: the hosting environment, Java, the OS, the JVM memory and the
  version of the application database."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase.analytics.core :as analytics]
   ;; Only for `mdb/db-type` and `mdb/application-database-details`: the type and the version of the app DB are status
   ;; fields, and the app-db module owns them.
   ^{:clj-kondo/ignore [:discouraged-namespace]}
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.metabot.tools.core :as tools]
   [metabase.premium-features.core :as premium-features]
   [metabase.util.log :as log]
   [metabase.util.system-info :as u.system-info])
  (:import
   (java.time ZoneId)))

(set! *warn-on-reflection* true)

(defn- version-line []
  (str "Metabase version: " config/mb-version-string
       (when-let [date (:date config/mb-version-info)]
         (str ", built " date))))

(defn- license-lines [hosted?]
  (let [features (sort (for [[feature on?] (premium-features/token-features)
                             :when on?]
                         (name feature)))]
    [(str "Hosting: " (if hosted? "Metabase Cloud" "self-hosted"))
     (str "Plan: " (or (premium-features/plan-alias) "unknown"))
     (str "Token features on: " (if (seq features) (str/join ", " features) "none"))]))

(defn- time-zone-line
  "The time zone of the JVM. Quartz runs the cron schedules of syncs in it. Alerts and dashboard subscriptions run in
  the Report Timezone setting, and in this time zone only when that setting is not set
  (`metabase.notification.task.send-trigger`)."
  []
  (str "Server time zone: " (ZoneId/systemDefault)))

(defn- app-db-version-line
  "The product and the JDBC driver of the application database, with their versions. The read needs a connection to
  the application database, so when it fails, the line says so, and the other lines of the status stay."
  []
  (str "Application database version: "
       (try
         (let [{:keys [database jdbc-driver]} (mdb/application-database-details)]
           (str (:name database) " " (:version database)
                ", JDBC driver " (:name jdbc-driver) " " (:version jdbc-driver)))
         (catch Exception e
           (log/warn e "The doctor could not read the version of the application database")
           "Metabase could not read it"))))

(defn- server-lines
  "The facts of a self-hosted server that a bug report holds, from the same functions. A bug report of Metabase Cloud
  does not hold Java, the OS, the JVM memory and the application database version. It holds the hosting environment,
  but on Cloud that value comes from the environment variables of the Cloud servers. None of these facts tells the
  admin of a Cloud instance something that they can change, so the tool shows them only on a self-hosted instance."
  []
  (let [info (u.system-info/system-info)]
    [(str "Hosting environment (from its environment variables): " (name (analytics/environment-type)))
     (str "Java: " (get info "java.version") " (" (get info "java.runtime.name") ", " (get info "java.vendor") ")")
     (str "OS: " (get info "os.name") " " (get info "os.version"))
     (str "JVM memory: max " (get info "jvm.max-memory")
          ", available processors " (get info "jvm.available-processors")
          (when-let [total (get info "system.total-memory")]
            (str ", total memory of the host " total)))
     (app-db-version-line)]))

(defn- app-db-line []
  (let [db-type (mdb/db-type)]
    (str "Application database: " (name db-type)
         (when (= :h2 db-type)
           ", which is not for production use"))))

(defn- instance-status
  "The status of this instance, as text for the model."
  []
  (let [hosted? (premium-features/is-hosted?)]
    (str/join "\n" (concat [(version-line)]
                           (license-lines hosted?)
                           [(time-zone-line) (app-db-line)]
                           (when-not hosted? (server-lines))))))

(defrecord InstanceStatusTool []
  tools/Tool
  (declaration [_]
    {:name        "instance_status"
     :description (str "Read the status of this Metabase instance: its version, hosting, plan, the license token "
                       "features that are on, the time zone of the server, and the type of its application database. "
                       "On a self-hosted instance, also the hosting environment, Java, the OS, the JVM memory and the "
                       "version of the application database. Call this first when you troubleshoot a problem.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}]})
  (handle [_ _args _ctx]
    (doctor.common/tool-output (instance-status))))

(def instance-status-tool
  "The `instance_status` tool."
  (->InstanceStatusTool))
