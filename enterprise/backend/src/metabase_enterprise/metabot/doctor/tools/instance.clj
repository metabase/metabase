(ns metabase-enterprise.metabot.doctor.tools.instance
  "The doctor tool that reads this Metabase instance as a whole: `instance_status`. Its output holds the version, the
  hosting, the plan, the names of the token features that are on (never the token) and the type of the application
  database (never its connection details)."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   ;; Only for `mdb/db-type`: the app-DB type is a status field, and no other module's `:api` gives it.
   #_{:clj-kondo/ignore [:discouraged-namespace]}
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.metabot.tools.core :as tools]
   [metabase.premium-features.core :as premium-features]))

(defn- version-line []
  (str "Metabase version: " config/mb-version-string
       (when-let [date (:date config/mb-version-info)]
         (str ", built " date))))

(defn- license-lines []
  (let [features (sort (for [[feature on?] (premium-features/token-features)
                             :when on?]
                         (name feature)))]
    [(str "Hosting: " (if (premium-features/is-hosted?) "Metabase Cloud" "self-hosted"))
     (str "Plan: " (or (premium-features/plan-alias) "unknown"))
     (str "Token features on: " (if (seq features) (str/join ", " features) "none"))]))

(defn- app-db-line []
  (let [db-type (mdb/db-type)]
    (str "Application database: " (name db-type)
         (when (= :h2 db-type)
           ", which is not for production use"))))

(defn- instance-status
  "The status of this instance, as text for the model."
  []
  (str/join "\n" (concat [(version-line)] (license-lines) [(app-db-line)])))

(defrecord InstanceStatusTool []
  tools/Tool
  (declaration [_]
    {:name        "instance_status"
     :description (str "Read the status of this Metabase instance: its version, hosting, plan, the license token "
                       "features that are on, and the type of its application database. Call this first when you "
                       "troubleshoot a problem.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}]})
  (handle [_ _args _ctx]
    (doctor.common/tool-output (instance-status))))

(def instance-status-tool
  "The `instance_status` tool."
  (->InstanceStatusTool))
