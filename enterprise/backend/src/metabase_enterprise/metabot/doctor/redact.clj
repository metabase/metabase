(ns metabase-enterprise.metabot.doctor.redact
  "The one point where the text that a doctor tool sends to the AI provider is redacted. Metabot also saves each tool
  output in the app DB and shows it in AI auditing, so each tool returns its output through
  [[metabase-enterprise.metabot.doctor.tools.common/tool-output]], which applies [[instance-redactor]] to the whole
  text.

  These values show as `[redacted]`, in any case and also as a part of a word ([[secret-values]]):

  - The sensitive connection details of each database, such as its password, and each password Secret that a database
    refers to.
  - The password of the isolated database user of each workspace database.
  - The value of each setting that is a secret, and the secrets inside the JSON settings of [[json-setting-secrets]].
  - The URL of each webhook, its user info, and the values of its auth info.
  - The embedding token or the UUID of a public link in the path of a request log line ([[token-patterns]]).
  - The start of one of these values before a `...`, where a text was cut.

  The redaction does not look for text that only looks like a secret.

  The `read_resource` and `search` tools of the doctor profile do not pass through this redaction. They are general
  Metabot tools, and other profiles send the same kinds of data to the provider. The doctor's `search` and
  `read_resource` also reach content that is not curated when the Metabot is limited to curated content. The docs
  tools `search_docs` and `read_doc` do not pass through it either: they show the public docs, which hold no secret
  of the instance, and a redacted word of the public docs would tell the secret.

  Some data is not redacted, on purpose:

  - An SMTP user name ([[user-name-settings]]). A user name alone does not sign in. Other Metabot tools already send
    email addresses to the provider, and a masked user name hides a typo that causes a refused login. A password, a
    key or a token is redacted also when it looks like an email address, as a random password can hold a `@` and a
    `.`.
  - A webhook URL that is only a scheme, a host and a port. The `notification_channels` tool shows that part of each
    webhook URL, and it holds no token.
  - The private key, certificate or key store of a database: a Secret of a kind other than password. The drivers give
    it to the database client as a file, so an error quotes the path of the file, not the key.
  - A secret that an admin puts in a field that is not for secrets, for example a password in the additional options
    of a JDBC connection. A driver error can quote that value, in a task error or in a log line, and the doctor does
    not remove it.
  - A part of a secret other than its start before a `...`, for example the token in the path of a webhook URL.
  - A secret that Metabase no longer stores, for example the password of a deleted database or a password that an admin
    changed. An older task history row or log line can still quote it, and it can still be valid in the other system.
  - The value of a login attribute that an error quotes, for example the slug of a destination database that does not
    exist, or a role that the database refuses. Metabase translates its own errors and a database writes its own, so a
    rule would find only some of them. The prompt tells the model not to repeat such a value.

  A tool does not quote the free-text arguments of its call, as a `[redacted]` there would tell that the argument
  matches a secret. The same guess is still possible with a text that a person first puts in the instance, for example
  the name of a database or the path of a request that the log holds. This is accepted, as each round of guesses needs
  a new text."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [metabase-enterprise.metabot.doctor.tools.setting-disclosure :as disclosure]
   [metabase-enterprise.workspaces.core :as workspaces]
   [metabase.channel.core :as channel]
   [metabase.llm.provider :as llm.provider]
   [metabase.settings.core :as setting]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouses.core :as warehouses])
  (:import
   (java.net URL URLDecoder URLEncoder)
   (java.nio.charset StandardCharsets)
   (java.util.regex Pattern)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- The matching ---------------------------------------------------

(def ^:private marker
  "The text that the redaction puts in place of a secret."
  "[redacted]")

(mu/defn match-can-hold-marker? :- :boolean
  "Whether a match of `text` in a redacted text can hold a part of a [[marker]], which is all that the redaction adds.
  It is true when `text` holds a `[` or a `]`, or when all of `text` is in the marker, in any case. Only such a `text`
  can match a redacted text and not the text before the redaction."
  [text :- :string]
  (boolean (or (str/includes? marker (u/lower-case-en text))
               (re-find #"[\[\]]" text))))

(def ^:private min-cut-length
  "The shortest start of a secret that the redaction replaces before a `...`, where a text was cut. A shorter start
  also matches the end of many texts that do not quote the value."
  4)

(def ^:private token-patterns
  "The patterns of the embedding tokens and the UUIDs of public links that the request log writes in the path of a
  request, at DEBUG. Group 1 of each is the token or the UUID. An embedding token opens its question or dashboard until
  it expires, and a UUID opens its question, dashboard, document or action for as long as it is shared, both with no
  sign-in. The redacted line no longer tells which embed or public link it was."
  [#"/api/(?:preview_embed|embed)/(?:pivot/|tiles/)?(?:card|dashboard)/([^/\s?#\"']+)"
   #"/api/ee/content-translation/dictionary/([^/\s?#\"']+)"
   #"/api/(?:ee/custom-viz-plugin/guest|preview_embed/custom-viz-plugin)/([^/\s?#\"']+)"
   #"/api/public/(?:pivot/|tiles/)?(?:card|dashboard|document|action)/([^/\s?#\"']+)"])

(defn- value-forms
  "The forms of `value` that an output can hold: as it is, URL-encoded with `+` and with `%20` for a space, as in a JSON
  string, and as in a JSON string whose text already quotes the value with escapes."
  [^String value]
  (let [form-encoded (URLEncoder/encode value StandardCharsets/UTF_8)
        json-escape  (fn [s]
                       (let [json-encoded (json/encode s)]
                         (subs json-encoded 1 (dec (count json-encoded)))))
        json-escaped (json-escape value)]
    [value
     form-encoded
     (str/replace form-encoded "+" "%20")
     json-escaped
     (json-escape json-escaped)]))

(defn- value-regex
  "The regex of `value`, in which each run of whitespace matches each run of whitespace of a text. So a value still
  matches when a tool indents or joins its lines, as `read_logs` and
  [[metabase-enterprise.metabot.doctor.tools.common/error-text]] do."
  [value]
  (str/join "\\s+" (map #(Pattern/quote %) (str/split value #"\s+"))))

(defn- match-spans
  "The `[start end]` of each match of group `group` of `pattern` in `text`, also of the matches that overlap."
  [^Pattern pattern group ^String text]
  (let [matcher (.matcher pattern text)]
    (loop [from 0, spans []]
      (if (.find matcher (int from))
        (recur (inc (.start matcher)) (conj spans [(.start matcher (int group)) (.end matcher (int group))]))
        spans))))

(defn- collapse-whitespace
  "`text` with each run of whitespace as one space, and for each character of the result, its position in `text`."
  [^String text]
  (let [sb        (StringBuilder.)
        positions (java.util.ArrayList.)]
    (loop [i 0, after-space? false]
      (when (< i (count text))
        (let [space? (Character/isWhitespace (.charAt text i))]
          (when-not (and space? after-space?)
            (.append sb (if space? \space (.charAt text i)))
            (.add positions i))
          (recur (inc i) space?))))
    [(str sb) positions]))

(defn- cut-start
  "The position in `text` of the longest start of `value` that ends at `end`, from [[min-cut-length]] characters on,
  compared with no regard to case, or nil when there is none."
  [^String text ^long end ^String value]
  (loop [length (min (count value) end)]
    (when (>= length (long min-cut-length))
      (let [start (- end length)]
        (if (.regionMatches text true start value 0 length)
          start
          (recur (dec length)))))))

(defn- cut-spans
  "The `[start end]` in `text` of the [[cut-start]] of each of `values` before each `...` of `text`. It compares the
  texts with each run of whitespace as one space, as `values` have it, so a start whose lines a tool indented or joined
  is found too."
  [text values]
  (when (and (seq values) (str/includes? text "..."))
    (let [[collapsed ^java.util.List positions] (collapse-whitespace text)]
      (for [[end]  (match-spans #"\.\.\." 0 collapsed)
            value  values
            :let   [start (cut-start collapsed end value)]
            :when  start]
        [(.get positions (int start)) (.get positions (int end))]))))

(defn- merge-spans
  "The `spans` in order, with those that overlap joined to one."
  [spans]
  (reduce (fn [merged [start end :as span]]
            (let [[last-start last-end] (peek merged)]
              (if (and last-end (< start last-end))
                (conj (pop merged) [last-start (max last-end end)])
                (conj merged span))))
          []
          (sort spans)))

(defn- replace-spans
  "`text` with each of the `spans`, in order and with no overlap, replaced with [[marker]]."
  [^String text spans]
  (str/join marker (map (fn [[_ end] [start _]] (subs text end start))
                        (cons [0 0] spans)
                        (concat spans [[(count text) nil]]))))

(mu/defn redactor :- ifn?
  "A function that gives a text with each match of the `values` and each token of [[token-patterns]] replaced with
  `[redacted]`. It compiles the patterns once, so one tool call builds it once. It trims each value, matches each of
  its [[value-forms]], and skips nil and blank values. A match ignores case and can be a part of
  a word, so a short value also changes the words that hold it. Whitespace in a value matches any whitespace.

  A JSON output can be invalid JSON after the redaction, for example when a match is a part of a number or of an
  escape sequence. Only the model reads a tool output, and Metabot does not parse it as JSON.

  The start of a value before a `...`, where a text was cut, is a match too, from [[min-cut-length]] characters on.
  All matches are found in the original text, before any replacement, and matches that overlap are replaced as one,
  so no part of a value stays and no `[redacted]` is changed.

  It redacts the finished output of a tool, so each rule matches a value after a change that a step before it made:

  - The URL-encoded forms: a driver or Metabase writes a value into a URL, for example the key pair passphrase in the
    JDBC URL of Snowflake, or a webhook auth value in a query param.
  - The start before a `...`: TaskHistory stores each string of its details cut, the log buffer cuts long messages and
    lines, and [[metabase-enterprise.metabot.doctor.tools.common/error-text]] and `read_logs` cut their texts.
  - The JSON form: `task_history` encodes each row as JSON, which escapes a `\"` or a `\\` in a value. An
    error message can already hold the value with escapes, for example in the printed `ex-data` of a cause, and the row
    then escapes it a second time.
  - Whitespace that matches any whitespace: `error-text` joins the lines of an error, and `read_logs` indents the
    lines of an event after its first line.

  A tool step that changes a value in another way needs a rule here."
  [values :- [:maybe [:sequential [:maybe :string]]]]
  (let [values   (into []
                       (comp (keep u/trimmed-string)
                             (mapcat value-forms)
                             ;; as [[cut-spans]] compares them; [[value-regex]] gives the same regex for it
                             (map #(str/replace % #"\s+" " "))
                             (distinct))
                       values)
        ;; CASE_INSENSITIVE alone ignores the case of ASCII letters only
        flags    (bit-or Pattern/CASE_INSENSITIVE Pattern/UNICODE_CASE)
        patterns (concat (map #(vector (Pattern/compile % flags) 0) (map value-regex values))
                         (map #(vector % 1) token-patterns))]
    (fn [text]
      (let [text (str text)]
        (->> (concat (mapcat (fn [[pattern group]] (match-spans pattern group text)) patterns)
                     (cut-spans text values))
             merge-spans
             (replace-spans text))))))

;;; ------------------------------------------------- The secrets ----------------------------------------------------

(def ^:private user-name-settings
  "The settings that the `settings` tool does not show because they can hold an access key id, but that hold a user
  name, not a password. Their values are not secrets: a user name alone does not sign in, and a common user name,
  such as the `apikey` of SendGrid, would hide that word in each output."
  #{:email-smtp-username :email-smtp-username-override})

(def ^:private json-setting-secrets
  "For each JSON setting that is `:sensitive?` or that the `settings` tool does not show because it is a secret, the
  function that gives the secrets inside its decoded value. The raw value of a JSON setting is a whole JSON document,
  such as `[]`. A text can hold that document where it does not quote the setting, and an output does not quote the
  whole document, so only the secret fields inside it are redacted. A JSON setting that holds no secret gives none."
  {:llm-providers                    llm.provider/connection-secret-values
   :oidc-providers                   (partial keep :client-secret)
   ;; it holds only the ID of the replication connection of each database
   :database-replication-connections (constantly nil)})

(defn- secret-setting?
  "Whether `setting` holds a secret: the `settings` tool does not show it because it is a secret, and it is not in
  [[user-name-settings]], or it is in [[json-setting-secrets]]. The `sign_in_status` tool reads `oidc-providers`, but
  not its client secrets."
  [{setting-name :name :as setting}]
  (or (and (= :secret (disclosure/disclosure setting))
           (not (contains? user-name-settings setting-name)))
      (contains? json-setting-secrets setting-name)))

(defn- setting-raw-values
  "The raw values of `setting` that can hold a secret: the value in effect and the value in the app DB. They differ
  when an environment variable overrides the stored value, which an older text can still quote. It gives none when the
  value in effect is the `:default`, or when there is no value: then the app DB holds no value either."
  [setting]
  (when (some-> (setting/get-raw-value-source setting) (not= :default))
    (distinct [(setting/get-raw-value setting) (setting/db-stored-value setting)])))

(defn- raw-value-secrets
  "The secrets in `raw-value`, a value of `setting`: the value itself, or for a JSON setting the secrets of
  [[json-setting-secrets]]."
  [setting raw-value]
  (if (= :json (:type setting))
    (if-let [secrets (get json-setting-secrets (:name setting))]
      (secrets (json/decode+kw raw-value))
      (log/warnf "The doctor does not know the secrets inside the JSON setting %s" (:name setting)))
    [raw-value]))

(defn- setting-secrets
  "The secrets in the value of each [[secret-setting?]], such as the SMTP password, the Slack app token and the API
  keys of the LLM provider connections. It reads the [[setting-raw-values]], as a getter can mask the value, or give
  nothing without a premium feature. So the `:init` of a setting with no value does not make and save a new secret. A
  `:default` is not read: it is in the source code, so it is no secret. A value that cannot be read is left out, so an
  environment variable that is not valid JSON does not stop the read of the stored value."
  []
  (for [setting   (vals @setting/registered-settings)
        :when     (secret-setting? setting)
        raw-value (setting-raw-values setting)
        :when     (string? raw-value)
        value     (try
                    (doall (raw-value-secrets setting raw-value))
                    (catch Throwable e
                      (log/debugf e "The doctor could not read a value of the setting %s" (:name setting))
                      nil))
        :when     (string? value)]
    value))

(mu/defn- parse-url :- [:maybe (ms/InstanceOfClass URL)]
  "`url` as a `java.net.URL`, or nil when it is not a URL. It reads a host that `java.net.URI` refuses, such as one with
  an underscore."
  [url :- [:maybe :string]]
  (try
    (some-> url io/as-url)
    (catch Exception _
      nil)))

(mu/defn url-origin :- [:maybe :string]
  "The scheme, host and port of `url`, without its user info, path and query, which can hold a token. It is nil when
  `url` is not a URL with a host."
  [url :- [:maybe :string]]
  (when-let [^URL url (parse-url url)]
    (when (seq (.getHost url))
      (str (.getProtocol url) "://" (.getHost url) (when (pos? (.getPort url)) (str ":" (.getPort url)))))))

(defn- origin-only?
  "Whether `url` holds no more than its [[url-origin]], and an optional `/` at its end."
  [url]
  (= (u/lower-case-en (str/replace (str/trim url) #"/$" ""))
     (some-> (url-origin url) u/lower-case-en)))

(defn- webhook-secrets
  "The URL of each webhook channel, unless it is [[origin-only?]], its user info as it is and decoded, and the strings
  and numbers anywhere in its auth info. The API stores only string auth values, but a webhook saved by an older
  version can hold a number or a nested map. A channel whose details do not decrypt is left out: Metabase cannot send
  to it either."
  []
  (for [details (channel/webhook-details)
        :let    [url (:url details)]
        value   (concat (when (and (string? url) (not (origin-only? url)))
                          [url])
                        (when-let [user-info (some-> ^URL (parse-url url) .getUserInfo)]
                          [user-info (URLDecoder/decode user-info StandardCharsets/UTF_8)])
                        (when (map? (:auth-info details))
                          (for [value (tree-seq coll? #(if (map? %) (vals %) (seq %)) (:auth-info details))
                                :when (or (string? value) (number? value))]
                            (str value))))]
    value))

(mu/defn secret-values :- [:vector :string]
  "Each secret that this instance stores and that an output can quote: the sensitive connection details of each
  database, the password of the isolated user of each workspace database, the values of the settings that are
  secrets, and the URL, user info and auth info of each webhook."
  []
  (vec (concat (warehouses/sensitive-detail-values)
               (workspaces/isolation-passwords)
               (setting-secrets)
               (webhook-secrets))))

(mu/defn instance-redactor :- ifn?
  "The [[redactor]] of the [[secret-values]] of this instance, for one tool call. It reads the secrets when it is
  built, so a call builds it once and uses it for each text of its output."
  []
  (redactor (secret-values)))
