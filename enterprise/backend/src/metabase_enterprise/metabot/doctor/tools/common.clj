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
  area names that setting, for example `disable-auto-sync` in the warehouse tools. A stored error text or a log line
  can quote a secret: [[tool-output]] puts the whole text through [[redact/instance-redactor]], which replaces each
  secret that the instance stores. [[metabase-enterprise.metabot.doctor.redact]] tells which data is not redacted. A log
  line from `read_logs` can quote a setting value that is not a secret, for example the host of a failed SMTP or LDAP
  test."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase-enterprise.metabot.doctor.redact :as redact]
   [metabase.api-scope.core :as api-scope]
   [metabase.metabot.tools.core :as tools]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.util.quoting :as quoting]
   [metabase.util.string :as u.str]
   [metabase.warehouses.core :as warehouses])
  (:import
   (java.time OffsetDateTime ZonedDateTime)))

(set! *warn-on-reflection* true)

(api-scope/defscope agent-doctor-read "agent:doctor:read"
  (deferred-tru "Read the status of this Metabase instance"))

(mu/defn tool-output :- [:map {:closed true} [:output :string]]
  "The result of a doctor tool, with `text` as its output. It redacts the whole text with `redact-text`, by default a new
  [[redact/instance-redactor]], so a field that a tool adds is redacted too. Each call of a tool, except the docs tools,
  returns its result through this function once.

  The `text` must not quote a free-text argument of the call, for example a name, a query or a time. A quoted argument
  that shows as `[redacted]` tells that it matches a secret, so a caller could find a secret one character at a time.

  A tool that also redacts a text before it is done, for example to filter it, gives its own redactor, so that a call
  builds one."
  ([text :- :string]
   (tool-output (redact/instance-redactor) text))
  ([redact-text :- ifn?
    text        :- :string]
   {:output (redact-text text)}))

(def max-error-length
  "The longest error text that a doctor tool shows for one task, connection test or query run."
  500)

(mu/defn error-text :- :string
  "`error` as one line of at most `max-length` characters, by default [[max-error-length]]. It joins the lines of a
  multi-line driver error, so the error stays on its line of the output, and it ends a shortened error with `...`.
  [[tool-output]] then redacts a secret in it, also one whose whitespace this joined or whose end this cut."
  ([error :- [:maybe :string]]
   (error-text error max-error-length))
  ([error      :- [:maybe :string]
    max-length :- pos-int?]
   (u.str/elide (str/trim (str/replace (str error) #"\s+" " ")) max-length)))

(mu/defn label :- :string
  "The name and the id of a database, a table or a question, as a tool shows it."
  [{:keys [id name]} :- [:map [:id pos-int?] [:name :string]]]
  (str name " (id " id ")"))

(mu/defn database :- :map
  "The database with `id`, also a destination database of database routing. A missing database is the declared
  `not-found` tool error."
  [id :- pos-int?]
  (tools/with-entity {:kind :database :id id}
    (warehouses/get-database id {:include-destination-databases? true})))

(mu/defn database-label :- :string
  "The name and the id of `database`, as [[label]] gives them. A destination database of database routing has no name
  in the output, because its name can be the value of a login attribute: only its id and the id of its router
  database."
  [{router-id :router_database_id :keys [id] :as database} :- [:map [:id pos-int?] [:name :string]]]
  (if router-id
    (str "a destination database of database routing (id " id ", router database id " router-id ")")
    (label database)))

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

(mu/defn qualified-name :- :string
  "The `names` of a table or a column and of what holds it, outermost first, joined with `.`, as
  `\"schema\".\"table\"`. It leaves out a nil name, such as the schema of a table with none, and quotes each other name
  as [[quoted-name]] does."
  [& names :- [:* [:maybe :string]]]
  (str/join "." (map quoted-name (remove nil? names))))

(def max-candidates
  "How many things that match a name a tool lists."
  10)

(mu/defn candidate-lines :- [:sequential :string]
  "The lines that list the things that match a name, when more than one matches: the heading `title`, `- <line>` for
  each of the first [[max-candidates]] of `match-lines` (one line for each match), a line when more match, and
  `call-again`, which tells the model how to call again for one of them."
  [title       :- :string
   match-lines :- [:sequential :string]
   call-again  :- :string]
  (concat [title]
          (for [line (take max-candidates match-lines)]
            (str "- " line))
          (when (> (count match-lines) max-candidates)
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
