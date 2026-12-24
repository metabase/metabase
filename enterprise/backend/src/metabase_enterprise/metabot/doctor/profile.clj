(ns metabase-enterprise.metabot.doctor.profile
  "The `:doctor` Metabot profile: it troubleshoots this instance for a superuser, from what its tools read, and it
  changes nothing."
  (:require
   [metabase-enterprise.metabot.doctor.tools.docs :as doctor.tools.docs]
   [metabase-enterprise.metabot.doctor.tools.filter :as doctor.filter]
   [metabase-enterprise.metabot.doctor.tools.instance :as doctor.instance]
   [metabase-enterprise.metabot.doctor.tools.logs :as doctor.logs]
   [metabase-enterprise.metabot.doctor.tools.notification :as doctor.notification]
   [metabase-enterprise.metabot.doctor.tools.permission :as doctor.permission]
   [metabase-enterprise.metabot.doctor.tools.question :as doctor.question]
   [metabase-enterprise.metabot.doctor.tools.settings :as doctor.settings]
   [metabase-enterprise.metabot.doctor.tools.sign-in :as doctor.sign-in]
   [metabase-enterprise.metabot.doctor.tools.task-history :as doctor.task-history]
   [metabase-enterprise.metabot.doctor.tools.warehouse :as doctor.warehouse]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.tools :as metabot.tools]))

(def doctor-search-tool
  "The doctor's `search` tool: the general one, which searches as the doctor profile. So it also finds content that is
  not curated when the Metabot is limited to curated content."
  (assoc metabot.tools/search-tool
         :description "Find a question, dashboard, table or other content by its name, to get its id."
         :search-opts {:profile-id "doctor"}))

;; Superusers only, in a private conversation: the doctor reads instance-wide state that only admins see, and the
;; owner of a conversation reads each tool output saved in it.
;; It needs its own token feature, `:metabot-doctor`, so that it can roll out apart from the other Metabot tools.
;; `read_resource` reads the definition of a question, and `search` finds a question by its name.
;; The prompt and the troubleshooting skills are files in this namespace's directory, so the whole doctor domain stays
;; together. Only the doctor gets the skills in `skills/`, and it loads them with `load_skill`.
(profiles/register-profile!
 {:name                  :doctor
  :prompt-resource       "metabase_enterprise/metabot/doctor/prompt.selmer"
  :skill-dir             "metabase_enterprise/metabot/doctor/skills"
  :max-iterations        20
  :superusers-only?      true
  :private-conversation? true
  :required-feature      :metabot-doctor
  :tools                 [#'doctor.instance/instance-status-tool
                          #'doctor.warehouse/database-overview-tool
                          #'doctor.warehouse/database-status-tool
                          #'doctor.warehouse/check-database-connection-tool
                          #'doctor.question/question-status-tool
                          #'doctor.permission/permission-status-tool
                          #'doctor.filter/filter-status-tool
                          #'doctor.logs/read-logs-tool
                          #'doctor.logs/read-task-logs-tool
                          #'doctor.notification/notification-channels-tool
                          #'doctor.task-history/notification-task-history-tool
                          #'doctor.task-history/task-history-tool
                          #'doctor.notification/alerts-and-subscriptions-tool
                          #'doctor.sign-in/user-status-tool
                          #'doctor.sign-in/sign-in-status-tool
                          #'doctor.settings/settings-tool
                          #'metabot.tools/read-resource-tool
                          #'doctor-search-tool
                          #'doctor.tools.docs/search-docs-tool
                          #'doctor.tools.docs/read-doc-tool]})
