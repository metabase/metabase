(ns metabase-enterprise.metabot.doctor.redact
  "The one point where the text that a doctor tool sends to the AI provider is redacted. Metabot also saves each tool
  output in the app DB and shows it in AI auditing, so each tool returns its output through [[redact]]."
  (:require
   [metabase.util.malli :as mu]))

(mu/defn redact :- :string
  "The text `s` to send to the AI provider, or `\"\"` for nil. It has no redaction rules yet, so it returns `s`
  unchanged."
  [s :- [:maybe :string]]
  (str s))
