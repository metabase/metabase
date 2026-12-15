(ns metabase-enterprise.metabot.doctor.tools.common
  "What all doctor tools share. The doctor's tools are read-only. Each namespace under `doctor.tools` holds the tools
  of one area of the instance, for example `instance`, `warehouse` and `notification`. Each tool reads one thing of
  the instance, for example one database or one question, and a skill tells the model how to diagnose one problem. So
  a new problem gets a skill, and changes a tool only when the tool does not show the state that the skill needs.

  Each tool requires `agent:doctor:read`. No Metabot permission grants this scope, so only a superuser, whose scope set
  is unrestricted, gets these tools. The profile also refuses other users, but the scope keeps the tools closed if a
  different profile lists one of them.

  The tools read instance state only through the `:api` functions of the modules that own it (for example
  `premium-features`), never through app-DB queries of their own, so the rules of that state stay in its module.

  Everything a tool returns goes to the AI provider and into the saved conversation. So a tool never shows a secret
  that it reads as a setting or a channel detail, and it shows a setting value only when its area names that setting,
  for example `disable-auto-sync` in the warehouse tools. A stored error text can quote a secret: [[redactor]]
  replaces the configured values that it knows, as they are, URL-encoded or cut, but not a part of a value or a
  secret that Metabase does not store. A log line from `read_logs` can quote a setting value, for example the
  host of a failed SMTP or LDAP test.

  [[tool-output]] puts the whole text through [[redact/redact]], which does not change the text yet. [[error-text]]
  also redacts each error before it shortens it, so a redaction rule sees the whole error. A tool that knows
  configured secrets an error can quote replaces them with [[redactor]] first."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase-enterprise.metabot.doctor.redact :as redact]
   [metabase.api-scope.core :as api-scope]
   [metabase.channel.models.channel :as models.channel]
   [metabase.channel.settings :as channel.settings]
   [metabase.util :as u]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.util.string :as u.str])
  (:import
   (java.net URL URLDecoder URLEncoder)
   (java.nio.charset StandardCharsets)
   (java.time OffsetDateTime ZonedDateTime)
   (java.util.regex Pattern)))

(set! *warn-on-reflection* true)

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
  "`time` to the second, with its offset, or `not yet` when it is nil."
  [time :- [:maybe [:or (ms/InstanceOfClass OffsetDateTime) (ms/InstanceOfClass ZonedDateTime)]]]
  (if time
    (str (t/truncate-to (t/offset-date-time time) :seconds))
    "not yet"))

(def ^:private min-cut-length
  "The shortest start of a value that [[redactor]] replaces at the end of a cut text. A shorter start also
  matches the end of many texts that do not quote the value."
  4)

(defn- cut-start-regex
  "A regex of the starts of `value`, from [[min-cut-length]] characters to all characters but one, at the end of a
  text that ends with `...`. Each character after the shortest start is in a nested optional group, so the regex grows
  with the length of `value`. It is nil when `value` is too short."
  [value]
  (when (> (count value) min-cut-length)
    (let [optional (subs value min-cut-length (dec (count value)))]
      (str (Pattern/quote (subs value 0 min-cut-length))
           (str/join (map #(str "(?:" (Pattern/quote (str %))) optional))
           (str/join (repeat (count optional) ")?"))
           "(?=\\.\\.\\.$)"))))

(mu/defn redactor :- ifn?
  "A function that gives a text with each match of the `values` replaced with `[redacted]`. It compiles one pattern
  once, so a tool that redacts many texts with the same values calls it once. It trims each value and skips nil and
  blank values. A match ignores case and can be a part of a word, so a short value also changes the words that hold it.

  When a text ends with `...`, as a text that [[u.str/elide]] cut does, the start of a value at that end also matches,
  from [[min-cut-length]] characters on. The pattern replaces in one pass from the start of the text, and at each
  place it tries the longest value first. So a user name does not break up the URL that holds it, also when the URL
  is cut, and no value matches inside an earlier `[redacted]`."
  [values :- [:maybe [:sequential [:maybe :string]]]]
  (let [values (->> values (keep u/trimmed-string) distinct (sort-by count >))]
    (if (empty? values)
      identity
      (let [pattern (Pattern/compile (str/join "|" (mapcat (fn [value]
                                                             (cons (Pattern/quote value)
                                                                   (some-> (cut-start-regex value) vector)))
                                                           values))
                                     Pattern/CASE_INSENSITIVE)]
        #(str/replace % pattern "[redacted]")))))

(mu/defn parse-url :- [:maybe (ms/InstanceOfClass URL)]
  "`url` as a `java.net.URL`, or nil when it is not a URL. The webhook send reads the URL the same way, so a host that
  `java.net.URI` refuses, such as one with an underscore, is read here too."
  [url :- [:maybe :string]]
  (try
    (some-> url io/as-url)
    (catch Exception _
      nil)))

(defn- url-secrets
  "The parts of a webhook `url` that the doctor replaces in error texts: the URL and its user info. The host
  stays, as `notification_channels` also shows it."
  [url]
  (let [^URL parsed (parse-url url)]
    (cons url (when-let [user-info (some-> parsed .getUserInfo)]
                [user-info (URLDecoder/decode user-info StandardCharsets/UTF_8)]))))

(defn- auth-info-values
  "The strings and the numbers, as text, anywhere in the webhook `auth-info`, and the URL-encoded form of each that is
  different. The API stores only string values, but a webhook saved by an older version can hold a number or a nested
  map. The send puts a `query-param` auth value URL-encoded in the URL, and the receiver can quote it in its error."
  [auth-info]
  (distinct
   (for [value   (tree-seq coll? #(if (map? %) (vals %) (seq %)) auth-info)
         :when   (or (string? value) (number? value))
         variant [(str value) (URLEncoder/encode (str value) StandardCharsets/UTF_8)]]
     variant)))

(mu/defn secret-values :- [:vector :string]
  "The configured values that error texts can quote and that the doctor does not show: the SMTP user and password, also
  those of the custom SMTP server of Metabase Cloud, the Slack app token, and the [[url-secrets]] and the
  [[auth-info-values]] of each webhook. It keeps only strings. The SMTP host is not one of them, as
  `notification_channels` shows it."
  []
  (filterv
   string?
   (concat
    [(channel.settings/email-smtp-username) (channel.settings/email-smtp-password)
     (channel.settings/email-smtp-username-override) (channel.settings/email-smtp-password-override)
     (channel.settings/unobfuscated-slack-app-token)]
    (for [{channel-type :type :keys [details]} (models.channel/channels)
          :when (= :channel/http channel-type)
          value (concat (url-secrets (:url details))
                        (when (map? (:auth-info details)) (auth-info-values (:auth-info details))))]
      value))))
