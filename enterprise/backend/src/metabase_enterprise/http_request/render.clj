(ns metabase-enterprise.http-request.render
  "The `request` template of an HTTP action filled in from a context, in a single pass: each value goes in as data,
  encoded for its position, and is never parsed again. Also what a save refuses in a template, and a template's request
  with a template action's config values filled in."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [metabase-enterprise.http-request.send :as send]
   [metabase.lib.core :as lib]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [ring.util.codec :as codec])
  (:import
   (clojure.lang ExceptionInfo)
   (graphql.language OperationDefinition OperationDefinition$Operation)
   (graphql.parser InvalidSyntaxException Parser ParserEnvironment)
   (java.net URI URISyntaxException)
   (java.nio.charset StandardCharsets)
   (java.util Locale)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- Placeholders -------------------------------------------------

(def ^:private namespace-names
  "The placeholder namespaces, each with the names it has, or `:any`."
  {:params  :any
   :user    #{"id" "email" "first_name" "last_name" "groups"}
   :env     :any
   :secrets :any
   :request #{"id"}
   :app     #{"slug" "entity_id"}
   :action  #{"entity_id"}
   :config  :any})

(def ^:private default-content-types
  {:json    "application/json"
   :form    "application/x-www-form-urlencoded"
   :text    "text/plain; charset=utf-8"
   :graphql "application/json"})

(def ^:private known-placeholder-pattern
  "What a `graphql` query can't hold: text that names a placeholder of a known namespace, as `{{params.x}}`. The query is
  sent as written, so such text would reach the service as braces."
  (re-pattern (str "\\{\\{\\s*(?:" (str/join "|" (map name (keys namespace-names))) ")\\.[^{}]*\\}\\}")))

;;; ---------------------------------------------------- GraphQL ---------------------------------------------------

(defn- graphql-operations
  "The type of each operation of the GraphQL document `query`, none for a document of fragments only. Throws
  `InvalidSyntaxException` for one that doesn't parse or passes the parser's limits, with an English message: the
  parser's own translations would follow the JVM's default locale, which the site locale sets, not the user's."
  [^String query]
  (let [environment (-> (ParserEnvironment/newParserEnvironment) (.document query) (.locale Locale/ROOT) .build)]
    (map #(.getOperation ^OperationDefinition %)
         (.getDefinitionsOfType (Parser/parse environment) OperationDefinition))))

(defn- graphql-syntax-error
  "Why the GraphQL document `query` doesn't parse, or nil."
  [query]
  (try
    (graphql-operations query)
    nil
    (catch InvalidSyntaxException e
      (tru "The query isn''t valid GraphQL: {0}" (ex-message e)))))

(defn- graphql-writes?
  "Whether the GraphQL document `query` holds a mutation or a subscription (the GraphQL spec, 2.3), wherever it comes;
  false for one that doesn't parse, which a save refuses."
  [query]
  (try
    (boolean (some #(not= OperationDefinition$Operation/QUERY %) (graphql-operations query)))
    (catch InvalidSyntaxException _
      false)))

;;; ----------------------------------------------- Reading templates ----------------------------------------------

(defn- invalid-parameters
  ([message]
   (invalid-parameters message nil))
  ([message data]
   (ex-info message (merge {:status-code 400 :error-code "invalid-parameters"} data))))

(def ^:private code-points
  "The private-use character that each escaped pair, and every `'`, stands as while the shared parser reads a template:
  text to it, and never part of a template."
  {"{{" "\uE000" "}}" "\uE001" "[[" "\uE002" "]]" "\uE003" "'" "\uE004"})

(def ^:private code-point-texts (set/map-invert code-points))

(def ^:private code-point-pattern #"[\uE000-\uE004]")

(defn- escape-pass
  "`template` with each escaped pair, and every `'`, as one of [[code-points]]. In a run of backslashes right before
  `{{`, `}}`, `[[` or `]]`, each `\\\\` is one backslash, and an odd last `\\` makes the first pair after the run text,
  so `\\{{{x}}` is the text `{{{x}}`. Backslashes elsewhere stay as written."
  [template]
  (-> template
      (str/replace #"(\\+)(\{\{|\}\}|\[\[|\]\])"
                   (fn [[_ run pair]]
                     (str (subs run 0 (quot (count run) 2))
                          (if (odd? (count run)) (code-points pair) pair))))
      ;; the shared parser reads `'` as the start or end of a SQL string, inside which a pair it can't parse is text
      (str/replace "'" (code-points "'"))))

(defn- unescape-token
  "`token`, as the shared parser reads a template after [[escape-pass]], with each character of [[code-points]] back as
  what it stands for."
  [token]
  (let [unescape #(str/replace % code-point-pattern code-point-texts)]
    (cond
      (string? token)                    (unescape token)
      (lib/parsed-param? token)          (update token :k unescape)
      (lib/parsed-optional-param? token) (update token :args #(mapv unescape-token %)))))

(defn- tokens
  "The string, placeholder and optional-block tokens of `template`, read with its escapes, as [[escape-pass]] says, and
  without the shared parser's rule that a pair it can't parse after a `'` is text. Throws a 400 for a template that
  doesn't parse or holds a character of [[code-points]]."
  [template]
  (when-let [c (re-find code-point-pattern template)]
    (throw (invalid-parameters (tru "Invalid template {0}: it can''t hold the character {1}."
                                    (pr-str template) (format "U+%04X" (int (first c)))))))
  (mapv unescape-token
        (try
          (lib/parse-parameters (escape-pass template) false)
          (catch Exception e
            (throw (invalid-parameters (tru "Invalid template {0}: {1}" (pr-str template) (ex-message e))))))))

(defn- placeholder
  "The namespace keyword and name of the placeholder token `token`, as `[:params \"deal_id\"]`. Throws a 400 for an
  unknown one."
  [{k :k}]
  (let [[ns-name placeholder-name] (str/split k #"\." 2)
        ns-key                     (keyword ns-name)
        names                      (namespace-names ns-key)]
    (when-not (and (seq placeholder-name)
                   (or (= :any names) (contains? names placeholder-name)))
      (throw (invalid-parameters (tru "Unknown placeholder {0}." (str "{{" k "}}")))))
    [ns-key placeholder-name]))

(defn- whole-placeholder
  "The placeholder token that `template-tokens` are, when they are one placeholder and nothing else."
  [[token :as template-tokens]]
  (when (and (= 1 (count template-tokens)) (lib/parsed-param? token))
    token))

;;; ------------------------------------------------- One token walk -----------------------------------------------

(defn- substitute
  "`template-tokens` with each placeholder replaced by the tokens `(replacement token)` gives, as `{:tokens :missing}`;
  nil marks the placeholder missing. An optional block is left out when a placeholder in it is missing, and stands as
  its tokens once none of its own placeholders is left, as a block needs one."
  [template-tokens replacement]
  (reduce (fn [acc token]
            (cond
              (string? token)           (update acc :tokens conj token)
              (lib/parsed-param? token) (if-some [replaced (replacement token)]
                                          (update acc :tokens into replaced)
                                          (update acc :missing conj (:k token)))
              :else                     (let [{replaced :tokens :keys [missing]} (substitute (:args token) replacement)]
                                          (cond
                                            (seq missing)                     acc
                                            (some lib/parsed-param? replaced) (update acc :tokens conj
                                                                                      (assoc token :args replaced))
                                            :else                             (update acc :tokens into replaced)))))
          {:tokens [] :missing []}
          template-tokens))

(defn- missing-message [missing]
  (tru "Missing values for {0}." (str/join ", " (map #(str "{{" % "}}") missing))))

;;; ---------------------------------------------------- Walkers ---------------------------------------------------

(defn- keep-entries
  "The `[k (f v)]` of each entry of the map `m`, in its order, but those whose value `f` makes `::missing`."
  [f m]
  (into []
        (keep (fn [[k v]]
                (let [v (f v)]
                  (when-not (= ::missing v) [k v]))))
        m))

(defn- walk-json
  "The JSON value `content` with `f` applied to each string in it, leaving out each map entry and list item that `f`
  makes `::missing`."
  [f content]
  (cond
    (string? content)     (f content)
    (map? content)        (into {} (keep-entries #(walk-json f %) content))
    (sequential? content) (into [] (comp (map #(walk-json f %)) (remove #{::missing})) content)
    :else                 content))

;;; ---------------------------------------------------- Checks ----------------------------------------------------

(defn- header-line-break-message [k]
  (tru "The value of the header {0} can''t contain a line break." (u/qualified-name k)))

(defn- same-name-errors
  "The errors of the names of `headers` that are equal ignoring case, by the path of each. The order of lines of one
  name is significant (RFC 9110, section 5.3), and the result cache sorts names lower-cased, which would merge them."
  [headers]
  (into {}
        (mapcat (fn [ks]
                  (when (next ks)
                    (let [message (tru "Header names can''t differ only in case: {0}."
                                       (str/join ", " (sort (map u/qualified-name ks))))]
                      (map (fn [k] [[:headers k] message]) ks)))))
        (vals (group-by (comp u/lower-case-en u/qualified-name) (keys headers)))))

(defn- header-errors
  "The errors of `headers`, a map of header name to template, by path: a name that isn't an HTTP token (RFC 9110),
  names equal ignoring case, and a template with a CR or LF."
  [headers]
  ;; every name, those whose value is missing included: the HTTP client writes names as they are, so a CR or LF in one
  ;; would add headers of its own, and `Host ` would get past the sender's drop of `Host`
  (merge-with
   #(str %1 " " %2)
   (into {}
         (keep (fn [[k template]]
                 (let [header-name (u/qualified-name k)]
                   (cond
                     (not (re-matches #"[!#$%&'*+.^_`|~0-9A-Za-z-]+" header-name))
                     [[:headers k] (tru "The header name {0} isn''t an HTTP token." (pr-str header-name))]

                     (and (string? template) (re-find #"[\r\n]" template))
                     [[:headers k] (header-line-break-message k)]))))
         headers)
   (same-name-errors headers)))

(defn- content-entries
  "The `[path template]` of each string in `content`, the content of a body, `path` being the keys that lead to it."
  [path content]
  (cond
    (string? content)     [[path content]]
    (map? content)        (mapcat (fn [[k v]] (content-entries (conj path k) v)) content)
    (sequential? content) (mapcat (fn [i v] (content-entries (conj path i) v)) (range) content)))

(defn- template-entries
  "The `[path template]` of every template string of `request-template`: its URL, header and query values, and the
  strings of its body's content or a `graphql` body's variables, never its query."
  [{:keys [url headers query body]}]
  (filter (comp string? second)
          (concat [[[:url] url]]
                  (for [[k v] headers] [[:headers k] v])
                  (for [[k v] query] [[:query k] v])
                  (content-entries [:body :content] (:content body))
                  (content-entries [:body :variables] (:variables body)))))

(defn- token-placeholders [template-tokens]
  (mapcat #(cond
             (lib/parsed-param? %)          [(placeholder %)]
             (lib/parsed-optional-param? %) (token-placeholders (:args %)))
          template-tokens))

(defn template-names
  "The names of the placeholders in `request-template` by namespace, a set for each (`{:params #{\"deal_id\"}
  :secrets #{} ...}`); nil when a template doesn't parse or names an unknown placeholder, which
  [[request-template-errors]] reports."
  [request-template]
  (try
    (reduce (fn [names [ns-key placeholder-name]]
              (update names ns-key conj placeholder-name))
            (update-vals namespace-names (constantly #{}))
            (mapcat (comp token-placeholders tokens second) (template-entries request-template)))
    (catch ExceptionInfo _
      nil)))

(defn- path-placeholders
  "The placeholders among the URL tokens `template-tokens` before literal text with a `?` or `#`, and whether such text
  came; one in a block ends nothing, as the block may be left out."
  [template-tokens]
  (reduce (fn [[found query?] token]
            (cond
              query?                    (reduced [found true])
              (string? token)           [found (boolean (re-find #"[?#]" token))]
              (lib/parsed-param? token) [(conj found (placeholder token)) false]
              :else                     [(into found (first (path-placeholders (:args token)))) false]))
          [[] false]
          template-tokens))

(defn path-parameter-names
  "The names of the `{{params.*}}` placeholders in the path of the URL of `request-template`: before the first literal
  `?` or `#`. Throws a 400 for a URL template that doesn't parse."
  [{:keys [url]}]
  (into #{}
        (keep (fn [[ns-key placeholder-name]] (when (= :params ns-key) placeholder-name)))
        (first (path-placeholders (tokens url)))))

(defn- template-errors
  "The message of the template of each of `entries`, `[path template]` pairs, that doesn't parse or names an unknown
  placeholder, by path."
  [entries]
  (into {}
        (keep (fn [[path template]]
                (try
                  (dorun (token-placeholders (tokens template)))
                  nil
                  (catch ExceptionInfo e
                    [path (ex-message e)]))))
        entries))

(def ^:private raw-url-namespaces
  "The namespaces whose values go in a URL as they are, so an env value can be a base URL."
  #{:env :secrets})

(defn- host-end
  "The index in `url` where its scheme and authority end: the first `/`, `?` or `#` after `scheme://`, or without
  `scheme://`, the first `/`, `?` or `#`; else the end of `url`."
  [url]
  (count (or (re-find #"^[^:/?#]*://[^/?#]*" url)
             (re-find #"^[^/?#]*" url))))

(defn- check-url
  "Throws unless `url` is an http or https URL with a host and no `.` or `..` path segment. The scheme and host are
  those [[send/origin]] reads, which binds secrets to origins, and the host is an IP address or a name of letters,
  digits, `.`, `-` and `_` (a Docker service name, `crm_backend`, has one)."
  [url]
  (let [^URI uri (try
                   (URI. url)
                   (catch URISyntaxException e
                     ;; not the message, which holds the URL and so any secret in it
                     (throw (invalid-parameters
                             (tru "The URL is invalid: {0} at index {1}." (.getReason e) (.getIndex e))))))]
    ;; an IPv6 address in brackets has passed the URI parser's own check above
    (when-not (some->> (send/origin url) second (re-matches #"[a-z0-9._-]+|\[.+\]"))
      (throw (invalid-parameters (tru "The URL must be an http or https URL with a host."))))
    ;; the decoded path, since some servers decode `%2F` and `%5C` before they resolve dot segments
    (when (some #{"." ".."} (str/split (or (.getPath uri) "") #"[/\\]"))
      (throw (invalid-parameters (tru "A path segment of the URL can''t be . or ..."))))))

(defn- host-message []
  (tru "The scheme and host of the URL must be literal or come from variables."))

(defn- host-token-ok? [token]
  (cond
    (string? token)           true
    (lib/parsed-param? token) (str/starts-with? (:k token) "env.")
    :else                     (every? host-token-ok? (:args token))))

(defn- after-host-block?
  "Whether `token` is an optional block whose text starts with `/`, `?` or `#`."
  [token]
  (and (lib/parsed-optional-param? token)
       (let [first-token (first (:args token))]
         (and (string? first-token) (boolean (re-find #"^[/?#]" first-token))))))

(defn- host-tokens
  "The tokens of the URL template `url` before [[host-end]], each placeholder and block counting as one character that
  is none of `:/?#`, leaving out a block whose text starts with `/`, `?` or `#`: filled in or not, it follows the host."
  [url]
  (let [url-tokens (remove after-host-block? (tokens url))
        end        (host-end (apply str (map #(if (string? %) % "x") url-tokens)))]
    (loop [[token & more] url-tokens
           position       0
           host-part      []]
      (if (or (nil? token) (>= position end))
        host-part
        (recur more (+ position (if (string? token) (long (count token)) 1)) (conj host-part token))))))

(defn- url-template-error
  "What [[render-request]] refuses in the URL template `url` whatever the values, or nil: a placeholder other than
  `{{env.*}}` in its [[host-tokens]], blocks included, or a literal scheme and host that [[check-url]] refuses. An env
  value can hold `:` or `/`, so [[render-request]] checks the rendered URL again."
  [url]
  (let [host-part (host-tokens url)]
    (cond
      (not (every? host-token-ok? host-part))
      (host-message)

      ;; the rendered URL starts with this scheme and host, and the rest of it can't change them
      (every? string? host-part)
      (let [literal (apply str host-part)]
        (try
          (check-url (subs literal 0 (host-end literal)))
          nil
          (catch ExceptionInfo e
            (ex-message e)))))))

(defn request-template-errors
  "What [[render-request]] refuses in `request-template` whatever the values, by the path of each part, or nil: a
  template that doesn't parse or names an unknown placeholder, a GET with a body, a `graphql` query that names a known
  placeholder or isn't valid GraphQL, what [[header-errors]] finds, and what [[url-template-error]] refuses."
  [{:keys [method url headers body] :as request-template}]
  (let [template-errors (template-errors (template-entries request-template))
        body-type       (keyword (name (or (:type body) :none)))]
    (not-empty
     (merge
      (when (and (= :get (keyword (u/lower-case-en (name method))))
                 (not= :none body-type))
        {[:body] (tru "A GET request can''t have a body.")})
      (when-let [message (when (= :graphql body-type)
                           (if-let [placeholder (re-find known-placeholder-pattern (:query body))]
                             (tru "The query is sent as written, so it can''t hold {0}. Pass values as $name through variables."
                                  placeholder)
                             (graphql-syntax-error (:query body))))]
        {[:body :query] message})
      (header-errors headers)
      (when-not (contains? template-errors [:url])
        (some->> (url-template-error url) (hash-map [:url])))
      template-errors))))

(defn write-reason
  "Why the result of `request-template`, whose placeholders are `names`, as [[template-names]] gives them, can't be
  kept, or nil: it sends an idempotency key, which means \"do this once\", or it writes, by its method or as a GraphQL
  mutation or subscription, and a kept result would answer a second write without sending it."
  [{:keys [method body]} names]
  (let [method (u/upper-case-en (u/qualified-name method))]
    (cond
      (seq (:request names))
      (tru "A request that sends {0}, an idempotency key, can''t cache its result." "{{request.id}}")

      (contains? #{"PUT" "PATCH" "DELETE"} method)
      (tru "A {0} request writes, so it can''t cache its result." method)

      (and (= "graphql" (some-> (:type body) u/qualified-name)) (graphql-writes? (:query body)))
      (tru "A GraphQL mutation or subscription writes, so it can''t cache its result."))))

;;; --------------------------------------------------- Rendering --------------------------------------------------

(defn- lookup
  "The value of the placeholder `token` in `ctx`, or nil."
  [ctx token]
  (let [[ns-key placeholder-name] (placeholder token)
        value                     (get-in ctx [ns-key placeholder-name])]
    ;; never left out like a missing parameter: a request without its credentials or base URL is a misconfiguration
    (when (and (nil? value) (#{:env :secrets} ns-key))
      (throw (ex-info (tru "{0} is not set." (str "{{" (:k token) "}}"))
                      {:status-code 400 :error-code "not-configured"})))
    value))

(defn- value->string
  [value]
  (if (sequential? value)
    (str/join "," (map value->string value))
    (str value)))

(defn- raw [_ns-key s] s)

(defn- encode-for-url
  "`s`, the value of a placeholder in namespace `ns-key`, as it goes in a URL: raw for [[raw-url-namespaces]], else
  url-encoded."
  [ns-key s]
  (if (raw-url-namespaces ns-key)
    s
    ;; `+` too, which a query string would decode as a space
    (str/replace (codec/url-encode s) "+" "%2B")))

(defn- render-template
  "`template-tokens` filled in from `ctx`, each value passed through `(encode ns-key s)`, as `{:s string :values
  [[ns-key start]]}`, `:values` holding the namespace and index in `:s` of each value put in. An optional block is left
  out when one of its values is missing; throws when a value outside one is."
  [template-tokens ctx encode]
  (let [{rendered :tokens :keys [missing]}
        (substitute template-tokens
                    (fn [token]
                      (when-some [value (lookup ctx token)]
                        (let [ns-key (first (placeholder token))]
                          [{::ns ns-key ::s (encode ns-key (value->string value))}]))))]
    (when-let [missing (seq (distinct missing))]
      (throw (invalid-parameters
              (missing-message missing)
              {:errors (into {}
                             (keep #(when-let [[_ slug] (re-matches #"params\.(.+)" %)]
                                      [slug (tru "This value is required.")]))
                             missing)})))
    (reduce (fn [{:keys [s] :as acc} token]
              (if (string? token)
                (update acc :s str token)
                (-> acc
                    (update :values conj [(::ns token) (count s)])
                    (update :s str (::s token)))))
            {:s "" :values []}
            rendered)))

(defn- render-value
  "The value of `template`: the value of its only placeholder as it is, or `::missing` when that has none; else the
  filled-in string. A `template` that isn't a string is its own value."
  [template ctx]
  (if-not (string? template)
    template
    (let [template-tokens (tokens template)]
      (if-let [token (whole-placeholder template-tokens)]
        (let [value (lookup ctx token)]
          (if (some? value) value ::missing))
        (:s (render-template template-tokens ctx raw))))))

(defn- form-string
  "The `[name value]` pairs `entries` url-encoded as a form, a list value repeating its name."
  [entries]
  (str/join "&" (for [[k value] entries
                      v         (if (sequential? value) value [value])]
                  (str (codec/form-encode (u/qualified-name k)) "=" (codec/form-encode (value->string v))))))

(defn- render-headers [headers ctx]
  (into {}
        (map (fn [[k value]]
               (let [s (value->string value)]
                 (when (re-find #"[\r\n]" s)
                   (throw (invalid-parameters (header-line-break-message k))))
                 [(u/qualified-name k) s])))
        (keep-entries #(render-value % ctx) headers)))

(defn- render-url [url query ctx]
  (let [{base :s values :values} (render-template (tokens url) ctx encode-for-url)
        query                    (form-string (keep-entries #(render-value % ctx) query))
        ;; the query goes before a fragment, which the client doesn't send
        fragment-start           (or (str/index-of base "#") (count base))
        before-fragment          (subs base 0 fragment-start)
        url                      (str (cond
                                        (str/blank? query)                  before-fragment
                                        (str/includes? before-fragment "?") (str before-fragment "&" query)
                                        :else                               (str before-fragment "?" query))
                                      (subs base fragment-start))
        end                      (host-end base)]
    (when (some (fn [[ns-key start]] (and (not (raw-url-namespaces ns-key)) (< start end))) values)
      (throw (invalid-parameters (host-message))))
    (check-url url)
    url))

(defn- render-body
  "`body`, of type `body-type`, filled in, as a string, or nil for no body. A `graphql` body's query goes in as written,
  and its `variables` key only when it has variables."
  [body-type {:keys [content query variables]} ctx]
  (let [value #(render-value % ctx)]
    (case body-type
      :none    nil
      :json    (json/encode (let [v (walk-json value content)] (when-not (= ::missing v) v)))
      :form    (form-string (keep-entries value content))
      :text    (:s (render-template (tokens content) ctx raw))
      :graphql (json/encode (cond-> {"query" query}
                              variables (assoc "variables" (walk-json value variables))))
      (throw (invalid-parameters (tru "Unknown body type {0}." (name body-type)))))))

(defn render-request
  "`request-template`, the `request` map of an HTTP action, filled in from `ctx`, the values by namespace and name
  (`{:params {\"deal_id\" 5} :env {\"crm_base_url\" \"https://crm\"}}`), as `{:method :url :headers :body-bytes
  :content-type :secret-names :env-names}`. A `Content-Type` header becomes `:content-type`, else the body type's
  default, nil without a body; the names are those of the secrets and env values the template names.

  Throws a 400 `invalid-parameters` for what [[request-template-errors]] finds, a missing value outside an optional
  block, a header value with a CR or LF, a rendered URL [[check-url]] refuses, or a value other than an env value or
  secret in its scheme or host; and a 400 `not-configured` for an env value or secret `ctx` lacks."
  [{:keys [method url headers query body] :as request-template} ctx]
  (let [method    (keyword (u/lower-case-en (name method)))
        body-type (keyword (name (or (:type body) :none)))]
    (when-let [[_path message] (first (request-template-errors request-template))]
      (throw (invalid-parameters message)))
    (let [headers          (render-headers headers ctx)
          content-type-key (some #(when (= "content-type" (u/lower-case-en %)) %) (keys headers))
          names            (template-names request-template)]
      {:method       method
       :url          (render-url url query ctx)
       :headers      (dissoc headers content-type-key)
       :body-bytes   (some-> ^String (render-body body-type body ctx) (.getBytes StandardCharsets/UTF_8))
       :content-type (if content-type-key
                       (get headers content-type-key)
                       (default-content-types body-type))
       :secret-names (:secrets names)
       :env-names    (:env names)})))

;;; ----------------------------------------------- Writing templates ----------------------------------------------

(def ^:private seam-patterns
  "By the first character `c` of a live token, the run of backslashes at the end of the text before it, and one last
  `c` after the run if there is one. Doubled, the run escapes nothing: not the live token's pair, nor the pair a last
  `c` makes with the live token's first character. With `{` that keeps the text as it is, as the shared parser opens a
  placeholder at the last two of three or more `{`: `\\{` before `{{x}}` is written `\\\\{`. A last `[` before `[[`, or
  `]` before `]]`, still crosses the delimiter, as the parser takes the first two, and no escape can write one alone
  there. A placeholder name ending in `}` never comes here: [[placeholder->template]] ends it with a space instead."
  {\{ #"(\\+)(\{?)\z"
   \} #"(\\+)(\}?)\z"
   \[ #"(\\+)(\[?)\z"
   \] #"(\\+)(\]?)\z"})

(def ^:private odd-run-patterns
  "By `[` or `]`, the first character of a live token, text that ends in an odd run of three or more of it, the run
  being group 2."
  {\[ #"(?s)((?:.*[^\[])?)(\[(?:\[\[)+)"
   \] #"(?s)((?:.*[^\]])?)(\](?:\]\])+)"})

(defn- escape-text
  "Text `s` as template text that [[tokens]] reads back as `s`, in a place where the pairs in `live` would open or close
  a placeholder or block; `next-char` is the first character of the live token that follows it, or nil."
  [s live next-char]
  (if-let [[_ head run] (some-> (odd-run-patterns next-char) (re-matches s))]
    ;; the run's escaped pairs end at the delimiter, its lone bracket before them, so none pairs with the delimiter
    (let [c (first run)]
      (str (escape-text (str head c) live nil) (str/join (repeat (quot (count run) 2) (str \\ c c)))))
    (cond-> (str/replace s #"(\\*)(\{\{|\}\}|\[\[|\]\])"
                         (fn [[_ run pair]]
                           ;; 2n + 1 backslashes keep a pair that would be live as text; 2n keep the n backslashes
                           ;; before a pair that is text already
                           (str run run (when (live pair) "\\") pair)))
      next-char (str/replace (seam-patterns next-char) "$1$1$2"))))

(defn- placeholder->template
  "The placeholder token `token` as template text, its name escaped as text that `}}` ends. A name ending in `}` gets a
  space before the `}}`, which reading trims, as `}}}` would end the placeholder one `}` early."
  [{k :k}]
  (if (str/ends-with? k "}")
    (str "{{" (escape-text k #{"{{" "}}" "[[" "]]"} nil) " }}")
    (str "{{" (escape-text k #{"{{" "}}" "[[" "]]"} \}) "}}")))

(defn- merge-text
  "`template-tokens` with adjacent strings joined into one."
  [template-tokens]
  (reduce (fn [acc token]
            (if (and (string? token) (string? (peek acc)))
              (conj (pop acc) (str (peek acc) token))
              (conj acc token)))
          []
          template-tokens))

(defn- tokens->template
  "`template-tokens`, strings of literal text, placeholders and optional blocks, as the template text that [[tokens]]
  reads as them: each pair that would read as live escaped, `{{` and `[[` anywhere in the text, `]]` in a block's, and
  every pair in a placeholder's name, and the backslashes before a pair or a live token doubled. A `}}`, and a `]]`
  outside a block, are text as they are. `in-block?` when they are the contents of an optional block."
  ([template-tokens]
   (tokens->template template-tokens false))
  ([template-tokens in-block?]
   (let [template-tokens (merge-text template-tokens)]
     (apply str (map (fn [token next-token]
                       (cond
                         (string? token)
                         (escape-text token
                                      (if in-block? #{"{{" "[[" "]]"} #{"{{" "[["})
                                      (cond
                                        (lib/parsed-param? next-token)          \{
                                        (lib/parsed-optional-param? next-token) \[
                                        in-block?                               \]))

                         (lib/parsed-param? token)
                         (placeholder->template token)

                         :else
                         (str "[[" (tokens->template (:args token) true) "]]")))
                     template-tokens
                     (concat (rest template-tokens) [nil]))))))

;;; ---------------------------------------------------- Config ----------------------------------------------------

(defn config-value-check
  "What the string config value `value` holds, read as template text: `{:text s}` for text only, its escapes read
  (`{{x}}` for `\\{{x}}`); `{:template true}` with `{{env.*}}` placeholders too; else `{:error message}`, for another
  placeholder, a `[[...]]` block, a lone `{{` or `[[`, or a template that doesn't parse."
  [value]
  (try
    (let [value-tokens (tokens value)]
      (cond
        (every? string? value-tokens)
        {:text (apply str value-tokens)}

        (every? #(or (string? %) (and (lib/parsed-param? %) (= :env (first (placeholder %))))) value-tokens)
        {:template true}

        :else
        {:error (tru "A config value can only hold text and {0} placeholders." "{{env.*}}")}))
    (catch ExceptionInfo e
      {:error (ex-message e)})))

(defn- renamed
  "The placeholder `token` with its name renamed through `renames`."
  [token renames]
  (let [[ns-key placeholder-name] (placeholder token)]
    (assoc token :k (str (name ns-key) "." (get-in renames [ns-key placeholder-name] placeholder-name)))))

(defn- config-tokens
  "The tokens the config value `value` puts in place of its placeholder: its literal text through `(encode :config s)`,
  and its `{{env.*}}` placeholders renamed through `renames`."
  [value renames encode]
  (if (string? value)
    ;; for a row written past the check of its config: a config value can't add placeholders of its own
    (if-let [error (:error (config-value-check value))]
      (throw (invalid-parameters error))
      (mapv #(if (string? %) (encode :config %) (renamed % renames)) (tokens value)))
    [(encode :config (value->string value))]))

(defn- fill-template
  "`template-tokens` as template text, each `{{config.*}}` placeholder replaced by the [[config-tokens]] of its value
  in `config` and each other renamed. Throws when a config value outside an optional block is missing."
  [template-tokens config renames encode]
  (let [{filled :tokens :keys [missing]}
        (substitute template-tokens
                    (fn [token]
                      (let [[ns-key placeholder-name] (placeholder token)]
                        (if (= :config ns-key)
                          (some-> (get config placeholder-name) (config-tokens renames encode))
                          [(renamed token renames)]))))]
    (when-let [missing (seq (distinct missing))]
      (throw (invalid-parameters (missing-message missing))))
    (tokens->template filled)))

(defn- fill-value
  "The value of `template` filled in: the value of its only placeholder as it is when that is a config one, or
  `::missing` when that has none, as [[render-value]] keeps a value's type; else the filled-in string."
  [template config renames]
  (if-not (string? template)
    template
    (let [template-tokens           (tokens template)
          [ns-key placeholder-name] (some-> (whole-placeholder template-tokens) placeholder)
          value                     (get config placeholder-name)]
      (cond
        (not= :config ns-key) (fill-template template-tokens config renames raw)
        (nil? value)          ::missing
        (string? value)       (tokens->template (config-tokens value renames raw))
        :else                 value))))

(defn fill-config
  "`request-template`, a template's request, with each `{{config.*}}` placeholder replaced by its value in `config`, by
  slug, as data, and each other placeholder renamed through `renames` (`{:secrets {\"github_token\" \"gh_support\"}}`).
  A value goes in as rendering would put it, keeps its type as a whole JSON or variables value, and is left out as
  rendering leaves out a missing parameter; its `{{env.*}}` placeholders stay, renamed, and its text, escaped pairs
  included, stays text. A GraphQL query is left as it is. Throws a 400 `invalid-parameters` for a template that doesn't
  parse, a missing value outside an optional block, and a value [[config-value-check]] refuses."
  [{:keys [headers query body] :as request-template} config renames]
  (let [value   #(fill-value % config renames)
        entries #(into {} (map (fn [[k v]] [k (value->string v)])) (keep-entries value %))
        text    (fn [encode] #(fill-template (tokens %) config renames encode))]
    (cond-> (update request-template :url (text encode-for-url))
      headers (update :headers entries)
      query   (update :query entries)
      body    (update :body (fn [body]
                              (case (some-> (:type body) u/qualified-name keyword)
                                :json    (update body :content #(let [v (walk-json value %)]
                                                                  (when-not (= ::missing v) v)))
                                :form    (update body :content entries)
                                :text    (update body :content (text raw))
                                :graphql (cond-> body
                                           (:variables body) (update :variables #(walk-json value %)))
                                body))))))
