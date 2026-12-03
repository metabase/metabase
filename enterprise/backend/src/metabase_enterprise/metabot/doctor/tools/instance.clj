(ns metabase-enterprise.metabot.doctor.tools.instance
  "The doctor tool that reads this Metabase instance as a whole: `instance_status`. Its output holds the version, the
  edition, the hosting, the plan and the names of the token features that are on, never the token."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase.config.core :as config]
   [metabase.metabot.tools.core :as tools]
   [metabase.premium-features.core :as premium-features]))

(set! *warn-on-reflection* true)

(defn- version-line []
  (str "Metabase version: " config/mb-version-string
       (when-let [date (:date config/mb-version-info)]
         (str ", built " date))))

(defn- edition-lines []
  (let [features (->> (premium-features/token-features)
                      (keep (fn [[feature on?]] (when on? (name feature))))
                      sort)]
    [(str "Edition: Enterprise code, "
          (if (premium-features/has-any-features?) "with an active license token" "without an active license token"))
     (str "Hosting: " (if (premium-features/is-hosted?) "Metabase Cloud" "self-hosted"))
     (str "Plan: " (or (premium-features/plan-alias) "unknown"))
     (str "Token features on: " (if (seq features) (str/join ", " features) "none"))]))

(defn- instance-status
  "The version, edition, hosting and plan of this instance, as text for the model."
  []
  (str/join "\n" (cons (version-line) (edition-lines))))

(defrecord InstanceStatusTool []
  tools/Tool
  (declaration [_]
    {:name        "instance_status"
     :description (str "Read the status of this Metabase instance: its version, edition, hosting, plan and the "
                       "license token features that are on. Call this first when you troubleshoot a problem.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}]})
  (handle [_ _args _ctx]
    (doctor.common/tool-output (instance-status))))

(def instance-status-tool
  "The `instance_status` tool."
  (->InstanceStatusTool))
