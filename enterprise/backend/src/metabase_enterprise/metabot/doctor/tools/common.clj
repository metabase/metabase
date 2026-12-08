(ns metabase-enterprise.metabot.doctor.tools.common
  "What all doctor tools share. The doctor's tools are read-only. Each namespace under `doctor.tools` holds the tools
  of one area of the instance, for example `instance` and `warehouse`. Each tool reads one thing of the instance, for
  example one database or one question, and a skill tells the model how to diagnose one problem. So a new problem
  gets a skill, and changes a tool only when the tool does not show the state that the skill needs.

  Each tool requires `agent:doctor:read`. No Metabot permission grants this scope, so only a superuser, whose scope set
  is unrestricted, gets these tools. The profile also refuses other users, but the scope keeps the tools closed if a
  different profile lists one of them.

  The tools read instance state only through the `:api` functions of the modules that own it (for example
  `premium-features`), never through app-DB queries of their own, so the rules of that state stay in its module.

  Everything a tool returns goes to the AI provider and into the saved conversation. So an output holds no setting
  values that a tool reads, and each area names the data that its outputs hold. The one exception is
  `disable-auto-sync` in the warehouse tools, a boolean that is not secret: when it is on, no scheduled sync runs. A
  log line from `read_logs` can quote a setting value, for example the host of a failed SMTP or LDAP test.

  [[tool-output]] puts the whole text through [[redact/redact]], which does not change the text yet. [[error-text]]
  also redacts each error before it shortens it, so a redaction rule sees the whole error."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase-enterprise.metabot.doctor.redact :as redact]
   [metabase.api-scope.core :as api-scope]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.util.string :as u.str]))

(api-scope/defscope agent-doctor-read "agent:doctor:read"
  (deferred-tru "Read the status of this Metabase instance"))

(mu/defn tool-output :- [:map {:closed true} [:output :string]]
  "The result of a doctor tool, with `text` as its output. It redacts the whole text, so a field that a tool adds is
  redacted too. Each tool returns its result through this function."
  [text :- :string]
  {:output (redact/redact text)})

(def max-error-length
  "The longest error text that a doctor tool shows for one task, connection test or query run."
  500)

(mu/defn error-text :- :string
  "`error` as one line of at most `max-length` characters, by default [[max-error-length]]. It first puts the whole
  error through [[redact/redact]], so that a secret is not split by a line break or by the cut. Then it joins the lines
  of a multi-line driver error, so the error stays on its line of the output, and it ends a shortened error with
  `...`."
  ([error :- [:maybe :string]]
   (error-text error max-error-length))
  ([error      :- [:maybe :string]
    max-length :- pos-int?]
   (u.str/elide (str/trim (str/replace (redact/redact error) #"\s+" " ")) max-length)))

(mu/defn label :- :string
  "The name and the id of a database, a table or a question, as a tool shows it."
  [{:keys [id name]} :- [:map [:id pos-int?] [:name :string]]]
  (str name " (id " id ")"))

(mu/defn format-time :- :string
  "`time` to the second, or `not yet` when it is nil."
  [time :- [:maybe ms/TemporalInstant]]
  (if time
    (str (t/truncate-to (t/offset-date-time time) :seconds))
    "not yet"))
