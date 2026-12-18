(ns metabase-enterprise.metabot.doctor.redact
  "The one point where the text that a doctor tool sends to the AI provider is redacted by general rules. Metabot also
  saves each tool output in the app DB and shows it in AI auditing, so each tool returns its output through [[redact]].

  The `read_resource` and `search` tools of the doctor profile do not pass through [[redact]]. They are general Metabot
  tools, and other profiles send the same kinds of data to the provider. The doctor's `search` and `read_resource` also
  reach content that is not curated when the Metabot is limited to curated content.

  Two kinds of data are not redacted, on purpose:

  - Email addresses. Other Metabot tools already send them to the provider: the system prompt has the email of the
    user, and query results and field values can hold emails. Masking them only here protects nothing, and a masked
    user name hides a typo that causes a refused login.
  - A secret that an admin puts in a field that is not for secrets, for example a password in the additional options
    of a JDBC connection. A driver error can quote that value, in a task error or in a log line, and the doctor does
    not remove it. Only the fields for secrets get protection."
  (:require
   [metabase.util.malli :as mu]))

(mu/defn redact :- :string
  "The text `s` to send to the AI provider, or `\"\"` for nil. It has no redaction rules yet, so it returns `s`
  unchanged."
  [s :- [:maybe :string]]
  (str s))
