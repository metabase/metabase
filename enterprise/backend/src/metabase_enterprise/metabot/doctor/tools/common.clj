(ns metabase-enterprise.metabot.doctor.tools.common
  "What all doctor tools share. The doctor's tools are read-only. Each namespace under `doctor.tools` holds the tools
  of one area of the instance, for example `instance` and `warehouse`. The doctor gets one tool more for each problem
  that it learns to diagnose.

  Each tool requires `agent:doctor:read`. No Metabot permission grants this scope, so only a superuser, whose scope set
  is unrestricted, gets these tools. The profile also refuses other users, but the scope keeps the tools closed if a
  different profile lists one of them.

  The tools read instance state only through the `:api` functions of the modules that own it (for example
  `premium-features`), never through app-DB queries of their own, so the rules of that state stay in its module.

  Everything a tool returns goes to the AI provider and into the saved conversation. So an output never holds setting
  values, and each area names the data that its outputs hold. [[tool-output]] puts the whole text through
  [[redact/redact]], which does not change the text yet."
  (:require
   [metabase-enterprise.metabot.doctor.redact :as redact]
   [metabase.api-scope.core :as api-scope]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(api-scope/defscope agent-doctor-read "agent:doctor:read"
  (deferred-tru "Read the health of this Metabase instance"))

(mu/defn tool-output :- [:map {:closed true} [:output :string]]
  "The result of a doctor tool, with `text` as its output. It redacts the whole text, so a field that a tool adds is
  redacted too. Each tool returns its result through this function."
  [text :- :string]
  {:output (redact/redact text)})
