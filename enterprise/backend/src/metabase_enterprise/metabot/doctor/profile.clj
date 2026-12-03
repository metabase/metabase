(ns metabase-enterprise.metabot.doctor.profile
  "The `:doctor` Metabot profile: it troubleshoots this instance for a superuser, from what its tools read, and it
  changes nothing."
  (:require
   [metabase-enterprise.metabot.doctor.tools.instance :as doctor.instance]
   [metabase-enterprise.metabot.doctor.tools.warehouse :as doctor.warehouse]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.tools :as metabot.tools]))

;; Superusers only, in a private conversation: the doctor reads instance-wide state that only admins see, and the
;; owner of a conversation reads each tool output saved in it.
;; It needs its own token feature, `:metabot-doctor`, so that it can roll out apart from the other Metabot tools.
;; `read_resource` reads the databases and the definition of a question. The troubleshooting skills associate with
;; `database_status`, so the doctor loads them with `load_skill`.
(profiles/register-profile!
 {:name                  :doctor
  :prompt-template       "doctor.selmer"
  :max-iterations        20
  :superusers-only?      true
  :private-conversation? true
  :required-feature      :metabot-doctor
  :tools                 [#'doctor.instance/instance-status-tool
                          #'doctor.warehouse/database-status-tool
                          #'doctor.warehouse/check-database-connection-tool
                          #'metabot.tools/read-resource-tool]})
