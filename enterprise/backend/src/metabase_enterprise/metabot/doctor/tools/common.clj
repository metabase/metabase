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
  that it reads as a setting or a channel detail. The `settings` tool shows a setting value only when
  [[metabase-enterprise.metabot.doctor.tools.setting-disclosure]] allows it, and another tool shows one only when its
  area names that setting, for example `disable-auto-sync` in the warehouse tools. A stored error text can quote a
  secret: [[redactor]] replaces the configured values that it knows, as they are, URL-encoded or cut, but not a part of
  a value or a secret that Metabase does not store. A log line from `read_logs` can quote a setting value, for example
  the host of a failed SMTP or LDAP test.

  [[tool-output]] puts the whole text through [[redact/redact]], which does not change the text yet. [[error-text]]
  also redacts each error before it shortens it, so a redaction rule sees the whole error. A tool that knows
  configured secrets an error can quote replaces them with [[redactor]] first."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase-enterprise.metabot.doctor.redact :as redact]
   [metabase.api-scope.core :as api-scope]
   [metabase.util :as u]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.util.quoting :as quoting]
   [metabase.util.string :as u.str])
  (:import
   (java.net URL)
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

(def ^:private line-breaks
  "A run of whitespace, also the Unicode line and paragraph separators and the next-line character, which a reader of
  the output can take for the end of a line."
  #"(?U)\s+")

(mu/defn- joined-lines :- :string
  "`s` on one line: each run of whitespace in it is one space."
  [s :- :string]
  (str/trim (str/replace s line-breaks " ")))

(mu/defn error-text :- :string
  "`error` as one line of at most `max-length` characters, by default [[max-error-length]]. It first puts the whole
  error through [[redact/redact]], so that a secret is not split by a line break or by the cut. Then it joins the lines
  of a multi-line driver error, so the error stays on its line of the output, and it ends a shortened error with
  `...`."
  ([error :- [:maybe :string]]
   (error-text error max-error-length))
  ([error      :- [:maybe :string]
    max-length :- pos-int?]
   (u.str/elide (joined-lines (redact/redact error)) max-length)))

(mu/defn label :- :string
  "The name and the id of a database, a table or a question, as a tool shows it."
  [{:keys [id name]} :- [:map [:id pos-int?] [:name :string]]]
  (str name " (id " id ")"))

(def ^:private max-name-length
  "The longest name that an output shows, for example of a question, a channel, a person or a group."
  100)

(mu/defn yes-no :- :string
  "\"yes\" when `yes?`, else \"no\"."
  [yes? :- :boolean]
  (if yes? "yes" "no"))

(mu/defn quoted-name :- :string
  "`entity-name`, cut at [[max-name-length]] characters, as [[quoting/quoted]] quotes it. Users other than admins write
  the names of questions, dashboards and people, so a name cannot close its quotes or add lines to the output."
  [entity-name :- [:maybe :string]]
  (quoting/quoted (u.str/elide (str entity-name) max-name-length)))

(mu/defn without-url-credentials :- :string
  "`text` with the parts of each URL in it that can hold a secret not shown: the user name and the password, and what
  follows the first `?`, `#` or `;`. When a URL has an `@` after one of these, only its scheme shows. An `@` in the
  path also removes the host."
  [text :- :string]
  (str/replace text
               #"(?i)\b([a-z][a-z0-9+.-]*://)([^\s\"]*)"
               (fn [[_ scheme address]]
                 (str scheme
                      ;; A password can hold an `@`, a `/`, a `?` or a `#` that is not escaped, and a query string can
                      ;; hold an `@`. So with an `@` after a `?`, the text before the `?` can be the host or a part of
                      ;; the password, and the text after the `@` can be the host or a part of a token.
                      (if (re-find #"(?s)[?#;].*@" address)
                        "[not shown]"
                        (-> address
                            (str/replace #"(?s)^.*@" "")
                            (str/replace #"(?s)([?#;]).*" "$1[not shown]")))))))

(mu/defn one-line :- :string
  "`s`, a name or other text that a person wrote, on one line of at most [[max-name-length]] characters."
  [s :- [:maybe :string]]
  (u.str/elide (joined-lines (str s)) max-name-length))

(mu/defn quoted :- :string
  "`text`, a name that a person wrote, in quotes, and `(id <id>)` after it, as a tool names a thing."
  [text :- [:maybe :string]
   id   :- [:or :string :int]]
  (str "\"" (one-line text) "\" (id " (one-line (str id)) ")"))

(mu/defn qualified-name :- :string
  "A table name with its schema in front, as `schema.name`, each on one line."
  [schema :- [:maybe :string]
   name   :- [:maybe :string]]
  (str (some-> schema one-line (str ".")) (one-line name)))

(def max-candidates
  "How many things that match a name a tool lists."
  10)

(mu/defn candidate-lines :- [:sequential :string]
  "The lines that list `rows`, the things that match a name, when more than one matches: the heading `title`, one line
  `- <line-fn row>` for each of the first [[max-candidates]] rows, a line when more match, and `call-again`, which tells
  the model how to call again for one of them."
  [title      :- :string
   rows       :- [:sequential :map]
   line-fn    :- ifn?
   call-again :- :string]
  (concat [title]
          (for [row (take max-candidates rows)]
            (str "- " (line-fn row)))
          (when (> (count rows) max-candidates)
            [(str "More than " max-candidates " match.")])
          [call-again]))

(mu/defn more-line :- [:maybe :string]
  "The line `(N more <unit>)` when `total`, the number of items, is more than `cap`, the number shown, else nil."
  [total :- :int
   cap   :- pos-int?
   unit  :- :string]
  (when (> total cap)
    (str "(" (- total cap) " more " unit ")")))

(mu/defn capped-lines :- [:sequential :string]
  "The first `cap` of `lines`, then a line `(N more <unit>)` when `lines` has more."
  [lines :- [:sequential :string]
   cap   :- pos-int?
   unit  :- :string]
  (into (vec (take cap lines)) (some-> (more-line (count lines) cap unit) vector)))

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

(defn- cut-span
  "The `[start end]` of the longest start of `value` that ends `text` before its last `...`, from [[min-cut-length]]
  characters on, compared with no regard to case. It is nil when there is none, or when `text` does not end with `...`."
  [^String text ^String value]
  (when (str/ends-with? text "...")
    (let [end (- (count text) 3)]
      (some (fn [^long length]
              (let [start (- end length)]
                (when (.regionMatches text true start value 0 length)
                  [start end])))
            (range (min (count value) end) (dec min-cut-length) -1)))))

(defn- match-spans
  "The `[start end]` of each match of `pattern` in `text`, also of the matches that overlap."
  [^Pattern pattern ^String text]
  (let [matcher (.matcher pattern text)]
    (loop [from 0, spans []]
      (if (.find matcher from)
        (recur (inc (.start matcher)) (conj spans [(.start matcher) (.end matcher)]))
        spans))))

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
  "A function that gives a text with each match of the `values` replaced with `[redacted]`. It compiles the patterns
  once, so a tool that redacts many texts with the same values calls it once. It trims each value and skips nil and
  blank values. A match ignores case and can be a part of a word, so a short value also changes the words that hold it.

  When a text ends with `...`, as a text that [[u.str/elide]] cut does, the start of a value at that end is a match
  too, from [[min-cut-length]] characters on. Matches that overlap are replaced as one, so no part of a value stays."
  [values :- [:maybe [:sequential [:maybe :string]]]]
  (let [values   (into [] (comp (keep u/trimmed-string) (distinct)) values)
        ;; CASE_INSENSITIVE alone ignores the case of ASCII letters only
        flags    (bit-or Pattern/CASE_INSENSITIVE Pattern/UNICODE_CASE)
        patterns (mapv #(Pattern/compile (Pattern/quote %) flags) values)]
    (fn [text]
      ;; all matches are found in the original text, before a replacement changes it
      (let [spans (merge-spans (concat (mapcat #(match-spans % text) patterns)
                                       (keep #(cut-span text %) values)))]
        (str/join "[redacted]" (map (fn [[_ end] [start _]] (subs text end start))
                                    (cons [0 0] spans)
                                    (concat spans [[(count text) nil]])))))))

(mu/defn parse-url :- [:maybe (ms/InstanceOfClass URL)]
  "`url` as a `java.net.URL`, or nil when it is not a URL. It reads a host that `java.net.URI` refuses, such as one with
  an underscore."
  [url :- [:maybe :string]]
  (try
    (some-> url io/as-url)
    (catch Exception _
      nil)))
