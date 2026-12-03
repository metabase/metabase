(ns metabase-enterprise.metabot.doctor.profile
  "The `:doctor` Metabot profile: it troubleshoots this instance for a superuser, from what its tools read, and it
  changes nothing."
  (:require
   [metabase-enterprise.metabot.doctor.tools :as doctor.tools]
   [metabase.metabot.agent.profiles :as profiles]))

;; Superusers only: the doctor reads instance-wide state that only admins see.
;; The profile has no skills yet, so it opts out of `load_skill`.
(profiles/register-profile!
 {:name             :doctor
  :prompt-template  "doctor.selmer"
  :max-iterations   20
  :superusers-only? true
  :skills?          false
  :tools            [#'doctor.tools/instance-status-tool]})
