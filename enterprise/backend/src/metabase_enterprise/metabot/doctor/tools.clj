(ns metabase-enterprise.metabot.doctor.tools
  "The doctor's read-only tools. v1 starts with `instance_status`, and gets one tool more for each problem that the
  doctor learns to diagnose.

  Each tool requires `agent:doctor:read`. No Metabot permission grants this scope, so only a superuser, whose scope set
  is unrestricted, gets these tools. The profile also refuses other users, but the scope keeps the tools closed if a
  different profile lists one of them.

  The tools read instance state only through the `:api` functions of the modules that own it (for example
  `premium-features`), never through app-DB queries of their own, so the rules of that state stay in its module.

  Everything a tool returns goes to the AI provider and into the saved conversation. So each output never holds
  connection details or setting values, and [[tool-output]] puts the whole text through [[redact/redact]]."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.metabot.doctor.redact :as redact]
   [metabase.api-scope.core :as api-scope]
   [metabase.config.core :as config]
   [metabase.metabot.tools.core :as tools]
   [metabase.premium-features.core :as premium-features]
   [metabase.util.i18n :refer [deferred-tru]]))

(set! *warn-on-reflection* true)

(api-scope/defscope agent-doctor-read "agent:doctor:read"
  (deferred-tru "Read the health of this Metabase instance"))

(defn- tool-output
  "The result of a doctor tool, with `text` as its output. It redacts the whole text, so a field that a tool adds is
  redacted too. Each tool returns its result through this function."
  [text]
  {:output (redact/redact text)})

;;; ------------------------------------------------ instance_status ------------------------------------------------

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
     :scope       agent-doctor-read
     :args        [:map {:closed true}]})
  (handle [_ _args _ctx]
    (tool-output (instance-status))))

(def instance-status-tool
  "The `instance_status` tool."
  (->InstanceStatusTool))
