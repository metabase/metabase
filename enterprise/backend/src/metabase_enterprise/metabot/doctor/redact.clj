(ns metabase-enterprise.metabot.doctor.redact
  "The one point where the text that a doctor tool sends to the AI provider is redacted. Metabot also saves each tool
  output in the app DB and shows it in AI auditing, so each tool returns its output through [[redact]]."
  (:require
   [metabase.util.malli :as mu]))

(mu/defn redact :- :string
  "It does not change the text yet: the redaction rules come with BOT-2820."
  [s :- [:maybe :string]]
  (str s))
