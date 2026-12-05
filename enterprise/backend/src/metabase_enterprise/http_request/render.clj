(ns metabase-enterprise.http-request.render
  "The `request` template of an HTTP action filled in from a context, in a single pass: each value goes in as data,
  encoded for its position, and is never parsed again."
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
   (java.net URI URISyntaxException)
   (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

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

(def known-placeholder-pattern
  "What a `graphql` query can't hold: text that names a placeholder of a known namespace, as `{{params.x}}`. The query is
  sent as written, so such text would reach the service as braces."
  (re-pattern (str "\\{\\{\\s*(?:" (str/join "|" (map name (keys namespace-names))) ")\\.[^{}]*\\}\\}")))

(def ^:private graphql-write-keywords #{"mutation" "subscription"})

(defn- graphql-name-char? [c]
  (or (= \_ c) (<= (int \0) (int c) (int \9)) (<= (int \A) (int c) (int \Z)) (<= (int \a) (int c) (int \z))))

(defn- graphql-name-end
  "The index in `query` where the run of GraphQL name characters that starts at `start` ends."
  ^long [^String query ^long start]
  (loop [i (inc start)]
    (if (and (< i (.length query)) (graphql-name-char? (.charAt query i)))
      (recur (inc i))
      i)))

(defn graphql-writes?
  "Whether the GraphQL document `query` holds a write: a name `mutation` or `subscription` outside every brace. One pass
  over the text skips whitespace, commas, `#` comments and strings, `\"...\"` with its `\\` escapes and
  `\"\"\"...\"\"\"`, and counts braces. Operation keywords stand only outside braces, so this finds the type of every
  operation, whatever definition comes first. A field such as `mutationLog` is inside braces and a word in a string is
  skipped, so the only false positive is a definition, variable or type named exactly `mutation` or `subscription`."
  [^String query]
  (let [n (.length query)]
    (loop [i 0, depth 0, state :code]
      (if (>= i n)
        false
        (let [c (.charAt query i)]
          (case state
            :comment (recur (inc i) depth (if (or (= \newline c) (= \return c)) :code :comment))
            :string  (case c
                       \\ (recur (+ i 2) depth :string)
                       \" (recur (inc i) depth :code)
                       (recur (inc i) depth :string))
            :block   (cond
                       (.startsWith query "\\\"\"\"" i) (recur (+ i 4) depth :block)
                       (.startsWith query "\"\"\"" i)   (recur (+ i 3) depth :code)
                       :else                            (recur (inc i) depth :block))
            :code    (cond
                       (= \# c)                       (recur (inc i) depth :comment)
                       (.startsWith query "\"\"\"" i) (recur (+ i 3) depth :block)
                       (= \" c)                       (recur (inc i) depth :string)
                       (= \{ c)                       (recur (inc i) (inc depth) :code)
                       (= \} c)                       (recur (inc i) (dec depth) :code)
                       (graphql-name-char? c)         (let [end (graphql-name-end query i)]
                                                        (if (and (not (pos? depth))
                                                                 (contains? graphql-write-keywords (subs query i end)))
                                                          true
                                                          (recur end depth :code)))
                       :else                          (recur (inc i) depth :code))))))))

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
  "`token`, as the shared parser reads a template after [[escape-pass]], with each character of [[code-points]] in its
  text, its placeholder's name or its block's tokens back as what it stands for."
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
  "The namespace keyword and name of the placeholder token `token`, as `[:params \"deal_id\"]`."
  [{k :k}]
  (let [[ns-name placeholder-name] (str/split k #"\." 2)
        ns-key                     (keyword ns-name)
        names                      (namespace-names ns-key)]
    (when-not (and (seq placeholder-name)
                   (or (= :any names) (contains? names placeholder-name)))
      (throw (invalid-parameters (tru "Unknown placeholder {0}." (str "{{" k "}}")))))
    [ns-key placeholder-name]))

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

(def ^:private raw-url-namespaces
  "The namespaces whose values go in a URL as they are, so an env value can be a base URL."
  #{:env :secrets})

(defn- encode-for-url
  "`s`, the value of a placeholder in namespace `ns-key`, as it goes in a URL: raw for [[raw-url-namespaces]], else
  url-encoded."
  [ns-key s]
  (if (raw-url-namespaces ns-key)
    s
    ;; `+` too, which a query string would decode as a space
    (str/replace (codec/url-encode s) "+" "%2B")))

(defn- render-tokens
  "`template-tokens` filled in as `{:s string :missing [name] :values [[ns-key start]]}`, with each value passed through
  `(encode ns-key s)` and `:values` holding the namespace and index in `:s` of each value put in. An optional block is
  left out when one of its values is missing."
  [template-tokens ctx encode]
  (reduce (fn [acc token]
            (cond
              (string? token)
              (update acc :s str token)

              (lib/parsed-param? token)
              (if-some [value (lookup ctx token)]
                (let [ns-key (first (placeholder token))]
                  (-> acc
                      (update :values conj [ns-key (count (:s acc))])
                      (update :s str (encode ns-key (value->string value)))))
                (update acc :missing conj (:k token)))

              (lib/parsed-optional-param? token)
              (let [{:keys [s missing values]} (render-tokens (:args token) ctx encode)
                    offset                     (count (:s acc))
                    shift                      (map (fn [[ns-key start]] [ns-key (+ offset start)]))]
                (cond-> acc
                  (empty? missing) (-> (update :s str s)
                                       (update :values into shift values))))))
          {:s "" :missing [] :values []}
          template-tokens))

(defn- render-template
  "`template-tokens` filled in from `ctx` as [[render-tokens]] does; throws when a value outside an optional block is
  missing."
  [template-tokens ctx encode]
  (let [{:keys [missing] :as rendered} (render-tokens template-tokens ctx encode)]
    (when-let [missing (seq (distinct missing))]
      (throw (invalid-parameters
              (tru "Missing values for {0}." (str/join ", " (map #(str "{{" % "}}") missing)))
              {:errors (into {}
                             (keep #(when-let [[_ slug] (re-matches #"params\.(.+)" %)]
                                      [slug (tru "This value is required.")]))
                             missing)})))
    rendered))

(defn- render-value
  "The value of `template`: the value of its only placeholder as it is, or `::missing` when that has none; else the
  filled-in string. A `template` that isn't a string is its own value."
  [template ctx]
  (if-not (string? template)
    template
    (let [[token :as template-tokens] (tokens template)]
      (if (and (= 1 (count template-tokens)) (lib/parsed-param? token))
        (let [value (lookup ctx token)]
          (if (some? value) value ::missing))
        (:s (render-template template-tokens ctx raw))))))

(defn- render-entries
  "The `[name value]` pairs of the map `templates`, each value filled in, without those whose only placeholder has no
  value."
  [templates ctx]
  (into []
        (keep (fn [[k template]]
                (let [value (render-value template ctx)]
                  (when-not (= ::missing value)
                    [(u/qualified-name k) value]))))
        templates))

(defn- form-string
  "The `[name value]` pairs `entries` url-encoded as a form, a list value repeating its name."
  [entries]
  (str/join "&" (for [[k value] entries
                      v         (if (sequential? value) value [value])]
                  (str (codec/form-encode k) "=" (codec/form-encode (value->string v))))))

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

(defn- render-headers [headers ctx]
  (into {}
        (map (fn [[k value]]
               (let [s (value->string value)]
                 (when (re-find #"[\r\n]" s)
                   (throw (invalid-parameters (header-line-break-message k))))
                 [k s])))
        (render-entries headers ctx)))

(defn- host-end
  "The index in `url` where its scheme and authority end: the first `/`, `?` or `#` after `scheme://`, or without
  `scheme://`, the first `/`, `?` or `#`; else the end of `url`."
  [url]
  (count (or (re-find #"^[^:/?#]*://[^/?#]*" url)
             (re-find #"^[^/?#]*" url))))

(defn- check-host-values
  "Throws when a value from a namespace other than [[raw-url-namespaces]] starts in the scheme or authority of the
  rendered `url`. `values` are the `[ns-key start]` of the values in it."
  [url values]
  (let [end (host-end url)]
    (when (some (fn [[ns-key start]]
                  (and (not (raw-url-namespaces ns-key)) (< start end)))
                values)
      (throw (invalid-parameters (tru "The scheme and host of the URL must be literal or come from variables."))))))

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

(defn- render-url [url query ctx]
  (let [{base :s values :values} (render-template (tokens url) ctx encode-for-url)
        query                    (form-string (render-entries query ctx))
        ;; the query goes before a fragment, which the client doesn't send
        fragment-start           (or (str/index-of base "#") (count base))
        before-fragment          (subs base 0 fragment-start)
        url                      (str (cond
                                        (str/blank? query)                  before-fragment
                                        (str/includes? before-fragment "?") (str before-fragment "&" query)
                                        :else                               (str before-fragment "?" query))
                                      (subs base fragment-start))]
    (check-host-values base values)
    (check-url url)
    url))

(defn- render-json [content ctx]
  (cond
    (string? content)     (render-value content ctx)
    (map? content)        (into {}
                                (keep (fn [[k v]]
                                        (let [v (render-json v ctx)]
                                          (when-not (= ::missing v) [k v]))))
                                content)
    (sequential? content) (into [] (comp (map #(render-json % ctx)) (remove #{::missing})) content)
    :else                 content))

(defn- render-body
  "`body`, of type `body-type`, filled in, as a string, or nil for no body. A `graphql` body's query goes in as written,
  and its `variables` key only when it has variables."
  [body-type {:keys [content query variables]} ctx]
  (case body-type
    :none    nil
    :json    (json/encode (let [value (render-json content ctx)]
                            (when-not (= ::missing value) value)))
    :form    (form-string (render-entries content ctx))
    :text    (:s (render-template (tokens content) ctx raw))
    :graphql (json/encode (cond-> {"query" query}
                            variables (assoc "variables" (render-json variables ctx))))
    (throw (invalid-parameters (tru "Unknown body type {0}." (name body-type))))))

(defn- content-entries
  "The `[path template]` of each string in `content`, the content of a body, `path` being the keys that lead to it."
  [path content]
  (cond
    (string? content)     [[path content]]
    (map? content)        (mapcat (fn [[k v]] (content-entries (conj path k) v)) content)
    (sequential? content) (mapcat (fn [i v] (content-entries (conj path i) v)) (range) content)))

(defn- template-entries
  "The `[path template]` of every template string of `request-template`, `path` being its keys in
  `request-template`: its URL, its header and query values, and the strings of its body's content or, for a `graphql`
  body, of its variables, never its query."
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
  "The names of the placeholders in `request-template`, the `request` map of an HTTP action, by namespace:
  `{:params #{\"deal_id\"} :env #{\"crm_base_url\"} :secrets #{} ...}`, with a set, maybe empty, for each namespace.
  Throws a 400 for a template that doesn't parse or a placeholder of no known namespace and name."
  [request-template]
  (reduce (fn [names [ns-key placeholder-name]]
            (update names ns-key conj placeholder-name))
          (update-vals namespace-names (constantly #{}))
          (mapcat (comp token-placeholders tokens second) (template-entries request-template))))

(defn- path-placeholders
  "The placeholders among `template-tokens`, the tokens of a URL template, that come before literal text with a `?` or
  `#`, and whether such text came. A `?` or `#` in a `[[...]]` block ends nothing after the block, which may be left
  out."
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
  "The tokens of the URL template `url` in its scheme and host part, as [[host-placeholders-ok?]] finds it."
  [url]
  (let [url-tokens (remove after-host-block? (tokens url))
        end        (host-end (apply str (map #(if (string? %) % "x") url-tokens)))]
    (loop [[token & more] url-tokens
           position       0
           host-part      []]
      (if (or (nil? token) (>= position end))
        host-part
        (recur more (+ position (if (string? token) (long (count token)) 1)) (conj host-part token))))))

(defn host-placeholders-ok?
  "Whether the scheme and host of the URL of `request-template` hold only literal text and `{{env.*}}` placeholders, as
  far as the template shows. An env value can itself hold `:` or `/`, so [[render-request]] checks the rendered URL
  again.

  The host part of the template is what comes before the first `/`, `?` or `#` after `scheme://`, or, without
  `scheme://`, before the first `/`, `?` or `#`. In finding it, each placeholder and each `[[...]]` block counts as one
  character that is none of `:/?#`, and a `[[...]]` block whose text starts with `/`, `?` or `#` is left out: filled in
  or not, it comes after the host. Every placeholder in the host part, those in `[[...]]` blocks included, must be
  `{{env.*}}`. So `{{env.base}}/deals/{{params.id}}`, `{{env.base}}?q={{params.q}}`, `{{env.base}}[[/{{params.id}}]]`
  and `https://{{env.host}}/x` pass, and `https://{{params.host}}/x` and `{{env.base}}{{params.path}}` don't.

  Throws a 400 for a URL template that doesn't parse."
  [{:keys [url]}]
  (every? host-token-ok? (host-tokens url)))

(defn- url-template-error
  "The message of what [[render-request]] refuses in the URL template `url` whatever the values, or nil: a host part
  that fails [[host-placeholders-ok?]], or a literal host part that isn't the scheme and host of an http or https
  URL."
  [url]
  (let [host-part (host-tokens url)]
    (cond
      (not (every? host-token-ok? host-part))
      (tru "The scheme and host of the URL must be literal or come from variables.")

      ;; the rendered URL starts with this scheme and host, and the rest of it can't change them
      (every? string? host-part)
      (let [literal (apply str host-part)]
        (try
          (check-url (subs literal 0 (host-end literal)))
          nil
          (catch ExceptionInfo e
            (ex-message e)))))))

(defn request-template-errors
  "What [[render-request]] refuses in `request-template` whatever the values, as a map of the path of each refused
  part, its keys in `request-template`, to the message; nil when it refuses nothing. That is a template that doesn't
  parse or names an unknown placeholder, a GET with a body, a `graphql` query that [[known-placeholder-pattern]]
  matches, a header name that isn't an HTTP token (RFC 9110), header names equal ignoring case, a header template with
  a CR or LF, a URL that fails [[host-placeholders-ok?]], and a URL whose scheme and host, when literal, aren't those
  of an http or https URL."
  [{:keys [method url headers body] :as request-template}]
  (let [template-errors (template-errors (template-entries request-template))
        body-type       (keyword (name (or (:type body) :none)))]
    (not-empty
     (merge
      (when (and (= :get (keyword (u/lower-case-en (name method))))
                 (not= :none body-type))
        {[:body] (tru "A GET request can''t have a body.")})
      (when-let [placeholder (and (= :graphql body-type) (re-find known-placeholder-pattern (:query body)))]
        {[:body :query] (tru "The query is sent as written, so it can''t hold {0}. Pass values as $name through variables."
                             placeholder)})
      (header-errors headers)
      (when-not (contains? template-errors [:url])
        (some->> (url-template-error url) (hash-map [:url])))
      template-errors))))

(defn render-request
  "`request-template`, the `request` map of an HTTP action, filled in from `ctx`, a map of placeholder namespace to a
  map of name to value (`{:params {\"deal_id\" 5} :env {\"crm_base_url\" \"https://crm\"} ...}`). Returns

    {:method       :post
     :url          \"https://crm/api/v2/deals/5?source=metabase\"
     :headers      {\"Authorization\" \"Bearer ...\"}
     :body-bytes   bytes-or-nil
     :content-type \"application/json\"
     :secret-names #{\"crm_api_token\"}
     :env-names    #{\"crm_base_url\"}}

  `:content-type` is the value of a `Content-Type` header if there is one, which is then left out of `:headers`, or the
  default for the body type; nil without a body. `:secret-names` and `:env-names` are those the template names.

  Throws a 400 `invalid-parameters` for what [[request-template-errors]] finds, a missing value outside an optional
  block, a header value with a CR or LF, a URL that isn't http or https or has a `.` or `..` path segment, or a value
  from a namespace other than env or secrets in the rendered scheme or host; and a 400 `not-configured` for an env
  value or secret `ctx` lacks."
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

(defn config-value-error
  "What is wrong with `value`, the value of a config entry of an action that uses a template, or nil. A string is read
  as template text and may hold only text and `{{env.*}}` placeholders: no other placeholder, no `[[...]]` block, and
  no lone `{{` or `[[`. A pair it escapes, as `\\{{`, is text, and so is a lone `}}` or `]]`, as in a template;
  [[fill-config]] writes its text back with escapes wherever the template would read it as live."
  [value]
  (when (string? value)
    (try
      (when-not (every? #(or (string? %)
                             (and (lib/parsed-param? %) (= :env (first (placeholder %)))))
                        (tokens value))
        (tru "A config value can only hold text and {0} placeholders." "{{env.*}}"))
      (catch ExceptionInfo e
        (ex-message e)))))

(defn literal-text
  "The text that `template` stands for when it holds only text, its escapes read, as `{{x}}` for `\\{{x}}`; nil when it
  holds a placeholder or block. Throws a 400 for a template that doesn't parse."
  [template]
  (let [template-tokens (tokens template)]
    (when (every? string? template-tokens)
      (apply str template-tokens))))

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

(defn- renamed
  "The placeholder `token` with its name renamed through `renames`."
  [token renames]
  (let [[ns-key placeholder-name] (placeholder token)]
    (assoc token :k (str (name ns-key) "." (get-in renames [ns-key placeholder-name] placeholder-name)))))

(defn- config-tokens
  "The tokens the config value `value` puts in place of its placeholder: its literal text through `(encode :config s)`,
  and its `{{env.*}}` placeholders renamed through `renames`."
  [value renames encode]
  (when-let [error (config-value-error value)]
    (throw (invalid-parameters error)))
  (if (string? value)
    (mapv #(if (string? %) (encode :config %) (renamed % renames)) (tokens value))
    [(encode :config (value->string value))]))

(defn- fill-tokens
  "`template-tokens` filled in, as `{:tokens tokens :missing [name]}`: each `{{config.*}}` placeholder replaced by the
  [[config-tokens]] of its value in `config`, each other placeholder renamed through `renames`. An optional block is
  left out when a config value in it is missing, as rendering leaves it out when a value in it is. A block left with no
  placeholder of its own is its tokens: every value in it is set, so rendering would always keep it, and a block
  without a placeholder doesn't parse."
  [template-tokens config renames encode]
  (reduce (fn [acc token]
            (cond
              (string? token)
              (update acc :tokens conj token)

              (lib/parsed-param? token)
              (let [[ns-key placeholder-name] (placeholder token)
                    value                     (get config placeholder-name)]
                (cond
                  (not= :config ns-key) (update acc :tokens conj (renamed token renames))
                  (some? value)         (update acc :tokens into (config-tokens value renames encode))
                  :else                 (update acc :missing conj (:k token))))

              (lib/parsed-optional-param? token)
              (let [{filled :tokens :keys [missing]} (fill-tokens (:args token) config renames encode)]
                (cond
                  (seq missing)                   acc
                  (some lib/parsed-param? filled) (update acc :tokens conj (assoc token :args filled))
                  :else                           (update acc :tokens into filled)))))
          {:tokens [] :missing []}
          template-tokens))

(defn- fill-string
  "The template `template` filled in as [[fill-tokens]] does, as template text; throws when a config value outside an
  optional block is missing."
  [template config renames encode]
  (let [{filled :tokens :keys [missing]} (fill-tokens (tokens template) config renames encode)]
    (when-let [missing (seq (distinct missing))]
      (throw (invalid-parameters (tru "Missing values for {0}." (str/join ", " (map #(str "{{" % "}}") missing))))))
    (tokens->template filled)))

(defn- fill-value
  "The value of `template` filled in: the value of its only placeholder as it is when that is a config one, or
  `::missing` when that has none, as [[render-value]] keeps a value's type; else the filled-in string."
  [template config renames]
  (if-not (string? template)
    template
    (let [[token :as template-tokens] (tokens template)
          [ns-key placeholder-name]   (when (and (= 1 (count template-tokens)) (lib/parsed-param? token))
                                        (placeholder token))
          value                       (get config placeholder-name)]
      (cond
        (not= :config ns-key) (fill-string template config renames raw)
        (nil? value)          ::missing
        (string? value)       (tokens->template (config-tokens value renames raw))
        :else                 value))))

(defn- fill-entries
  "The map `templates` with each value filled in as text, without those whose only placeholder is a missing config
  value."
  [templates config renames]
  (into {}
        (keep (fn [[k template]]
                (let [value (fill-value template config renames)]
                  (when-not (= ::missing value)
                    [k (value->string value)]))))
        templates))

(defn- fill-json [content config renames]
  (cond
    (string? content)     (fill-value content config renames)
    (map? content)        (into {}
                                (keep (fn [[k v]]
                                        (let [v (fill-json v config renames)]
                                          (when-not (= ::missing v) [k v]))))
                                content)
    (sequential? content) (into [] (comp (map #(fill-json % config renames)) (remove #{::missing})) content)
    :else                 content))

(defn fill-config
  "`request-template`, the request of a template, as the request of an HTTP action that uses it with `config`, the
  config values by slug: each `{{config.*}}` placeholder replaced by its value as data, and each other placeholder
  renamed through `renames`, new names by namespace and name (`{:secrets {\"github_token\" \"github_token_support\"}}`).

  A value goes in as rendering would put it: url-encoded in the URL, a value of its own type in a JSON body or GraphQL
  variables when it is the whole string, and as text elsewhere. A string value may hold `{{env.*}}` placeholders, which
  stay placeholders and are renamed. A missing value is left out as rendering leaves out a missing parameter: its
  optional block, or the header, query, form, JSON or variables entry it is the whole of. A GraphQL query is left as
  it is. The filled-in text reads as the template and the values do: their text, the pairs they escape included, stays
  text, written with escapes where it would read as a placeholder or block.

  Throws a 400 `invalid-parameters` for a template that doesn't parse, a missing value outside an optional block, and a
  value that [[config-value-error]] refuses."
  [{:keys [url headers query body] :as request-template} config renames]
  (cond-> (assoc request-template :url (fill-string url config renames encode-for-url))
    headers (assoc :headers (fill-entries headers config renames))
    query   (assoc :query (fill-entries query config renames))
    body    (assoc :body (case (some-> (:type body) u/qualified-name keyword)
                           :json    (let [content (fill-json (:content body) config renames)]
                                      (assoc body :content (when-not (= ::missing content) content)))
                           :form    (update body :content fill-entries config renames)
                           :text    (update body :content fill-string config renames raw)
                           :graphql (cond-> body
                                      (:variables body) (update :variables fill-json config renames))
                           body))))
