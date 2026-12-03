(ns metabase-enterprise.metabot.doctor.tools.instance
  "The doctor tool that reads this Metabase instance as a whole: `instance_status`. Its output holds the version, the
  hosting, the plan and the names of the token features that are on, never the token."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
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

(defn- instance-status
  "The status of this instance, as text for the model."
  []
  (str/join "\n" (cons (version-line) (license-lines))))

(defrecord InstanceStatusTool []
  tools/Tool
  (declaration [_]
    {:name        "instance_status"
     :description (str "Read the status of this Metabase instance: its version, hosting, plan and the "
                       "license token features that are on. Call this first when you troubleshoot a problem.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}]})
  (handle [_ _args _ctx]
    (doctor.common/tool-output (instance-status))))

(def instance-status-tool
  "The `instance_status` tool."
  (->InstanceStatusTool))
