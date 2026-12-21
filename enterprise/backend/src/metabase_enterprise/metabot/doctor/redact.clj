(ns metabase-enterprise.metabot.doctor.redact
  "The one point where the text that a doctor tool sends to the AI provider is redacted. Metabot also saves each tool
  output in the app DB and shows it in AI auditing, so each tool returns its output through
  [[metabase-enterprise.metabot.doctor.tools.common/tool-output]], which applies [[instance-redactor]] to the whole
  text.

  The rule is the same for each tool: each secret that this instance stores shows as `[redacted]` ([[secret-values]]),
  and so does the embedding token in the path of a request log line ([[token-patterns]]). The redaction does not look
  for text that only looks like a secret.

  The `read_resource` and `search` tools of the doctor profile do not pass through this redaction. They are general
  Metabot tools, and other profiles send the same kinds of data to the provider. The doctor's `search` and
  `read_resource` also reach content that is not curated when the Metabot is limited to curated content.

  Some data is not redacted, on purpose:

  - Email addresses, also a secret value that is one, such as an SMTP user name. Other Metabot tools already send
    them to the provider: the system prompt has the email of the user, and query results and field values can hold
    emails. Masking them only here protects nothing, and a masked user name hides a typo that causes a refused login.
  - A webhook URL that is only a scheme, a host and a port. The `notification_channels` tool shows that part of each
    webhook URL, and it holds no token.
  - A secret that an admin puts in a field that is not for secrets, for example a password in the additional options
    of a JDBC connection. A driver error can quote that value, in a task error or in a log line, and the doctor does
    not remove it. Only the fields for secrets get protection.
  - A part of a secret, for example the token in the path of a webhook URL, and the secret fields inside a JSON
    setting, such as the API keys in `llm-providers`."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [metabase-enterprise.metabot.doctor.tools.setting-disclosure :as disclosure]
   [metabase.channel.core :as channel]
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

(def marker
  "The text that the redaction puts in place of a secret."
  "[redacted]")

(mu/defn match-can-hold-marker? :- :boolean
  "Whether a match of `text` in a redacted text can hold a part of what the redaction adds: a [[marker]], or the
  `\"[redacted]\"` of [[redactor]] where JSON has a value with no quotes. It is true when `text` holds a `[`, a `]` or a
  `\"`, or when all of `text` is in the marker, in any case. Only such a `text` can match a redacted text and not the
  text before the redaction."
  [text :- :string]
  (boolean (or (str/includes? marker (u/lower-case-en text))
               (re-find #"[\[\]\"]" text))))

(def ^:private min-cut-length
  "The shortest start of a secret that the redaction replaces before a `...`, where a text was cut. A shorter start
  also matches the end of many texts that do not quote the value."
  4)

(def ^:private token-patterns
  "The patterns of the embedding tokens that the request log writes in the path of a request, at DEBUG. Group 1 of each
  is the token. A token is not a stored secret, but it opens its question or dashboard until it expires. The token
  holds the id of the question or dashboard, so the redacted line no longer tells which embed it was."
  [#"/api/(?:preview_embed|embed)/(?:pivot/|tiles/)?(?:card|dashboard)/([^/\s?#\"']+)"
   #"/api/ee/content-translation/dictionary/([^/\s?#\"']+)"])

(defn- value-forms
  "The forms of `value` that an output can hold: as it is, URL-encoded with `+` and with `%20` for a space, and as in a
  JSON string."
  [^String value]
  (let [form-encoded (URLEncoder/encode value StandardCharsets/UTF_8)
        json-encoded (json/encode value)]
    (distinct [value
               form-encoded
               (str/replace form-encoded "+" "%20")
               (subs json-encoded 1 (dec (count json-encoded)))])))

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
      (if (and (< from (count text)) (.find matcher (int from)))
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

(defn- cut-spans
  "The `[start end]` in `text` of the longest start of `value` before each `...` of `text`, from [[min-cut-length]]
  characters on, compared with no regard to case. It compares the texts with each run of whitespace as one space, so a
  start whose lines a tool indented or joined is found too. `collapsed` is the [[collapse-whitespace]] of `text`, and
  `cut-ends` are the positions of the `...` in it. `value` has each run of whitespace as one space too."
  [[^String collapsed ^java.util.List positions] cut-ends ^String value]
  (for [^long end cut-ends
        :let      [start (some (fn [^long length]
                                 (let [start (- end length)]
                                   (when (.regionMatches collapsed true start value 0 length)
                                     start)))
                               (range (min (count value) end) (dec min-cut-length) -1))]
        :when     start]
    [(.get positions (int start)) (.get positions (int end))]))

(defn- unescaped?
  "Whether no backslash escapes the character of `text` at `i`: an even number of backslashes comes before it."
  [^String text ^long i]
  (even? (count (take-while #(= \\ (.charAt text (int %))) (range (dec i) -1 -1)))))

(defn- escape-at
  "The `[start end]` of the escape sequence of `text` that holds the position `i`, as JSON writes it: a backslash and
  one character, or `\\u` and four hex digits. It is nil when `i` is not in an escape sequence. A backslash starts
  one when it is [[unescaped?]]."
  [^String text ^long i]
  (loop [p i]
    (when (and (>= p 0) (> p (- i 6)))
      (if (and (= \\ (.charAt text p)) (unescaped? text p))
        (let [end (min (count text) (+ p (if (and (< (inc p) (count text)) (= \u (.charAt text (inc p)))) 6 2)))]
          (when (< i end)
            [p end]))
        (recur (dec p))))))

(defn- number-char?
  "Whether the character of `text` at `i` is a part of a number: a digit, one of `.eE+-` before a digit, or an `e`
  before a sign, as in `-1.5E-3`."
  [^String text ^long i]
  (let [char-in? (fn [chars ^long j] (and (< -1 j (count text)) (str/includes? chars (str (.charAt text j)))))]
    (or (char-in? "0123456789" i)
        (and (char-in? ".eE+-" i) (char-in? "0123456789" (inc i)))
        (and (char-in? "eE" i) (char-in? "+-" (inc i))))))

(defn- snap-span
  "`span` made larger so that it holds each escape sequence and each number that it starts or ends in, whole. A
  replacement then does not leave a lone backslash or a part of a number, which break a JSON output: for example a
  match that starts at the `n` of a `\\n`, or a value `123456` in the number `-1234567.5E3`. It repeats until the span
  stays the same, because a number can end in the hex digits of an escape before it, as in `\\u0007123456`."
  [^String text span]
  (loop [[start end :as span] span]
    (let [start   (or (first (escape-at text start)) start)
          end     (max end (or (second (escape-at text (dec end))) end))
          start   (if (number-char? text start)
                    (long (or (last (take-while #(number-char? text %) (range start -1 -1))) start))
                    start)
          end     (if (number-char? text (dec end))
                    (long (or (first (drop-while #(number-char? text %) (range end (count text)))) (count text)))
                    end)
          snapped [start end]]
      (if (= snapped span)
        span
        (recur snapped)))))

(defn- in-quotes
  "For each of the `positions` of `text`, in order, whether it is inside quotes on its line: after an odd number of
  `\"` that no backslash escapes. A JSON string cannot hold a line break, so this is true inside each string of a JSON
  output. It reads `text` once."
  [^String text positions]
  (loop [i 0, quoted? false, [position & more :as positions] positions, result []]
    (cond
      (empty? positions)       result
      (>= i (long position))   (recur i quoted? more (conj result quoted?))
      :else                    (let [c (.charAt text i)]
                                 (recur (if (= \\ c) (+ i 2) (inc i))
                                        (case c \" (not quoted?) \newline false quoted?)
                                        positions
                                        result)))))

(defn- json-value-span?
  "Whether `span` stands in `text` where a JSON value stands with no quotes: not `quoted?`, after a `:`, `,` or `[`,
  and before a `,`, `}` or `]`, with only whitespace between. The redaction puts its `[redacted]` in quotes there, so
  that a JSON output stays valid when a number is a secret."
  [^String text quoted? [start end]]
  (let [non-blank (fn [positions]
                    (first (remove #(Character/isWhitespace ^Character %) (map #(.charAt text (int %)) positions))))]
    (boolean (and (not quoted?)
                  (#{\: \, \[} (non-blank (range (dec start) -1 -1)))
                  (#{\, \} \]} (non-blank (range end (count text))))))))

(defn- unescaped-quote?
  "Whether the character of `text` at `i` is a `\"` that no backslash escapes."
  [^String text ^long i]
  (and (< -1 i (count text))
       (= \" (.charAt text i))
       (unescaped? text i)))

(defn- without-edge-quotes
  "`span` without a `\"` that no backslash escapes at its start or its end. Such a quote starts or ends a JSON
  string, so the replacement keeps it, and a JSON output stays valid when a secret holds the quotes around a key."
  [^String text [start end]]
  (let [start (if (unescaped-quote? text start) (inc start) start)
        end   (if (and (< start end) (unescaped-quote? text (dec end))) (dec end) end)]
    [start end]))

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

(mu/defn redactor :- ifn?
  "A function that gives a text with each match of the `values` and each token of [[token-patterns]] replaced with
  `[redacted]`. It compiles the patterns once, so one tool call builds it once. It trims each value, matches each of
  its [[value-forms]], and skips nil and blank values and email addresses. A match ignores case and can be a part of
  a word, so a short value also changes the words that hold it. Whitespace in a value matches any whitespace. A match
  that starts or ends in an escape sequence of a JSON string replaces the whole sequence, so a JSON output stays
  valid.

  A match that starts or ends in a number replaces the whole number, and a match where JSON has a value with no
  quotes shows as `\"[redacted]\"`, so a JSON output stays valid when a number is a secret. A match keeps a `\"` that
  no backslash escapes at its start or end, as it can start or end a JSON string.

  The start of a value before a `...`, where a text was cut, is a match too, from [[min-cut-length]] characters on.
  All matches are found in the original text in one pass, and matches that overlap are replaced as one, so no part of
  a value stays and no `[redacted]` is changed."
  [values :- [:maybe [:sequential [:maybe :string]]]]
  (let [values   (into []
                       (comp (keep u/trimmed-string)
                             (remove u/email?)
                             (mapcat value-forms)
                             (distinct))
                       values)
        ;; CASE_INSENSITIVE alone ignores the case of ASCII letters only
        flags    (bit-or Pattern/CASE_INSENSITIVE Pattern/UNICODE_CASE)
        patterns (concat (map #(vector (Pattern/compile % flags) 0) (distinct (map value-regex values)))
                         (map #(vector % 1) token-patterns))
        ;; the values as [[cut-spans]] compares them
        cut-values (into [] (comp (map #(str/replace % #"\s+" " ")) (distinct)) values)]
    (fn [text]
      (let [text      (str text)
            collapsed (when (and (seq cut-values) (str/includes? text "...")) (collapse-whitespace text))
            cut-ends  (when collapsed (map first (match-spans #"\.\.\." 0 (first collapsed))))
            spans     (merge-spans (sequence
                                    (comp (map #(without-edge-quotes text (snap-span text %)))
                                          (filter (fn [[start end]] (< start end))))
                                    (concat (mapcat (fn [[pattern group]] (match-spans pattern group text)) patterns)
                                            (when collapsed
                                              (mapcat #(cut-spans collapsed cut-ends %) cut-values)))))
            gaps      (map (fn [[_ end] [start _]] (subs text end start))
                           (cons [0 0] spans)
                           (concat spans [[(count text) nil]]))
            redacted  (map (fn [span quoted?] (if (json-value-span? text quoted? span) (str "\"" marker "\"") marker))
                           spans
                           (in-quotes text (map first spans)))]
        (apply str (interleave gaps (concat redacted [""])))))))

;;; ------------------------------------------------- The secrets ----------------------------------------------------

(defn- setting-secrets
  "The stored value of each setting whose value the `settings` tool does not show because it is a secret, also the
  SMTP password and the Slack app token. It reads the raw value, as a getter can mask it. It reads only a value that
  the instance stores or gets from an environment variable, so the `:init` of a setting with no value does not make
  and save a new secret. A `:default` is not read: it is in the source code, so it is no secret. A JSON setting is not
  read: its raw value is a whole JSON document, such as `[]`, which a text can hold where it does not quote the
  setting, and an output does not quote the whole document."
  []
  (for [setting (vals @setting/registered-settings)
        :when   (and (= :secret (disclosure/disclosure setting))
                     (not= :json (:type setting)))
        :let    [value (try
                         (when (some-> (setting/get-raw-value-source setting) (not= :default))
                           (setting/get-raw-value setting))
                         (catch Throwable e
                           (log/debugf e "The doctor could not read the setting %s" (:name setting))
                           nil))]
        :when   (string? value)]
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
  database, the values of the settings that are secrets, and the URL, user info and auth info of each webhook."
  []
  (vec (concat (warehouses/sensitive-detail-values) (setting-secrets) (webhook-secrets))))

(mu/defn instance-redactor :- ifn?
  "The [[redactor]] of the [[secret-values]] of this instance, for one tool call. It reads the secrets when it is
  built, so a call builds it once and uses it for each text of its output."
  []
  (redactor (secret-values)))
