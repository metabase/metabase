(ns metabase-enterprise.http-request.render
  "The `request` template of an HTTP action filled in from a context, in a single pass: each value goes in as data,
  encoded for its position, and is never parsed again. Also what a save refuses in a template."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [medley.core :as m]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase-enterprise.http-request.send :as send]
   [metabase.lib.core :as lib]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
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
  {:params    :any
   :user      #{"id" "email" "first_name" "last_name" "groups"}
   :variables :any
   :secrets   :any
   :request   #{"id"}
   :app       #{"slug" "entity_id"}
   :action    #{"entity_id"}})

(def ^:private default-content-types
  {:json    "application/json"
   :form    "application/x-www-form-urlencoded"
   :text    "text/plain; charset=utf-8"
   :graphql "application/json"})

(def ^:private known-placeholder-pattern
  "What a `graphql` query can't hold: text that names a placeholder of a known namespace, as `{{params.x}}`. The query
  is sent as written, so such text would reach the service as braces."
  (re-pattern (str "\\{\\{\\s*(?:" (str/join "|" (map name (keys namespace-names))) ")\\.[^{}]*\\}\\}")))

;;; ---------------------------------------------------- GraphQL ---------------------------------------------------

(defn- graphql-operations
  "The type of each operation of the GraphQL document `query`, none for a document of fragments only. Throws
  `InvalidSyntaxException`, with an English message, for one that doesn't parse or exceeds the parser's limits."
  [^String query]
  ;; the parser's own translations would follow the JVM's default locale, which the site locale sets, not the user's
  (let [environment (-> (ParserEnvironment/newParserEnvironment) (.document query) (.locale Locale/ROOT) .build)]
    (map #(.getOperation ^OperationDefinition %)
         (.getDefinitionsOfType (Parser/parse environment) OperationDefinition))))

(defn- graphql-query-error
  "Why the `graphql` body's query `query` can't be sent, or nil: it names a known placeholder, or isn't valid GraphQL."
  [query]
  (if-let [named (re-find known-placeholder-pattern query)]
    (tru "The query is sent as written, so it can''t hold {0}. Pass values as $name through variables." named)
    (try
      (graphql-operations query)
      nil
      (catch InvalidSyntaxException e
        (tru "The query isn''t valid GraphQL: {0}" (ex-message e))))))

(defn- graphql-writes?
  "Whether the GraphQL document `query` holds a mutation or a subscription (the GraphQL spec, 2.3), wherever it comes;
  false for one that doesn't parse, which a save refuses."
  [query]
  (try
    (boolean (some #(not= OperationDefinition$Operation/QUERY %) (graphql-operations query)))
    (catch InvalidSyntaxException _
      false)))

;;; ----------------------------------------------- Reading templates ----------------------------------------------

(def ^:private invalid-parameters (partial send/error 400 "invalid-parameters"))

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
  (let [[namespace-part placeholder-name] (str/split k #"\." 2)
        ns-key                            (keyword namespace-part)
        names                             (namespace-names ns-key)]
    (when-not (and (seq placeholder-name)
                   (or (= :any names) (contains? names placeholder-name)))
      (throw (invalid-parameters (tru "Unknown placeholder {0}." (str "{{" k "}}")))))
    [ns-key placeholder-name]))

(defn- whole-placeholder
  "The placeholder token that `template-tokens` are, when they are one placeholder and nothing else."
  [[token :as template-tokens]]
  (when (and (= 1 (count template-tokens)) (lib/parsed-param? token))
    token))

(defn- method-key
  "`method`, a keyword or a string such as `\"POST\"`, as a lower-case keyword."
  [method]
  (keyword (u/lower-case-en (u/qualified-name method))))

(defn- body-type-key
  "The type of `body` as a keyword, `:none` for no body."
  [body]
  (keyword (u/qualified-name (or (:type body) :none))))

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

(defn- check-not-missing
  "Throws a 400 naming the placeholders `missing`, as `params.deal_id`, with an error for each parameter among them."
  [missing]
  (when-let [missing (seq (distinct missing))]
    (throw (invalid-parameters
            (missing-message missing)
            :errors (into {}
                          (keep #(when-let [[_ slug] (re-matches #"params\.(.+)" %)]
                                   [slug (tru "This value is required.")]))
                          missing)))))

(defn- value->string
  [value]
  (if (sequential? value)
    (str/join "," (map value->string value))
    (str value)))

(defn- raw [_ns-key s _before] s)

(defn- render-template
  "`template-tokens` with each placeholder replaced by `(value-of token)`, passed through `(encode ns-key s before)`,
  `before` being the text that comes before it, as `{:s string :values [[ns-key name start]]}`, `:values` holding the
  namespace, name and index in `:s` of each value put in. An optional block is left out when one of its values is nil.
  Outside one, a missing parameter throws and any other missing value is empty text."
  [template-tokens value-of encode]
  (let [{rendered :tokens :keys [missing]}
        (substitute template-tokens
                    (fn [token]
                      (when-some [value (value-of token)]
                        (let [[ns-key placeholder-name] (placeholder token)]
                          [{::ns ns-key ::name placeholder-name ::value (value->string value)}]))))]
    ;; only a parameter is the caller's to send; a user without a last name, or no app in a test, is no caller's error
    (check-not-missing (filter #(str/starts-with? % "params.") missing))
    (reduce (fn [{:keys [s] :as acc} token]
              (if (string? token)
                (update acc :s str token)
                (-> acc
                    (update :values conj [(::ns token) (::name token) (count s)])
                    (update :s str (encode (::ns token) (::value token) s)))))
            {:s "" :values []}
            rendered)))

(defn- sample-url
  "The URL template tokens `url-tokens` rendered by [[render-template]] with x for every placeholder, so with every
  optional block in."
  [url-tokens]
  (render-template url-tokens (constantly "x") raw))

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
  "The errors of the names of `headers` that are equal ignoring case, by the path of each."
  [headers]
  ;; the order of one name's lines is significant (RFC 9110, section 5.3), and the result cache's key sorts names
  ;; lower-cased, which would merge them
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

(mu/defn template-names
  "The names of the placeholders in `request-template` by namespace, a set for each (`{:params #{\"deal_id\"}
  :secrets #{} ...}`); nil when a template doesn't parse or names an unknown placeholder, which
  [[request-template-errors]] reports."
  [request-template :- ::http-request.schema/request-template]
  (try
    (reduce (fn [names [ns-key placeholder-name]]
              (update names ns-key conj placeholder-name))
            (update-vals namespace-names (constantly #{}))
            (mapcat (comp token-placeholders tokens second) (template-entries request-template)))
    (catch ExceptionInfo _
      nil)))

(mu/defn path-parameter-names
  "The names of the `{{params.*}}` placeholders in the path of the URL of `request-template`: before its first literal
  `?` or `#`, an optional block's too. Throws a 400 for a URL template that doesn't parse."
  [{:keys [url]} :- ::http-request.schema/request-template]
  (let [{:keys [s values]} (sample-url (tokens url))
        end                (count (re-find #"[^?#]*" s))]
    (into #{}
          (keep (fn [[ns-key placeholder-name start]] (when (and (= :params ns-key) (< start end)) placeholder-name)))
          values)))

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
  "The namespaces whose values go in a URL as they are before its query, so a variable can be a base URL and a secret
  a path."
  #{:variables :secrets})

(defn- host-end
  "The index in `url` where its scheme and authority end: the first `/`, `?` or `#` after `scheme://`, or without
  `scheme://`, the first `/`, `?` or `#`; else the end of `url`."
  [url]
  (count (or (re-find #"^[^:/?#]*://[^/?#]*" url)
             (re-find #"^[^/?#]*" url))))

(defn- check-url
  "Throws unless `url` is an http or https URL whose host, as [[send/origin]] reads it, is an IP address or a name of
  letters, digits, `.`, `-` and `_`, and that has no `.` or `..` path segment."
  [url]
  (let [^URI uri (try
                   (URI. url)
                   (catch URISyntaxException e
                     ;; not the message, which holds the URL and so any secret in it
                     (throw (invalid-parameters
                             (tru "The URL is invalid: {0} at index {1}." (.getReason e) (.getIndex e))))))]
    ;; `_` for a Docker service name, as `crm_backend`; an IPv6 address in brackets has passed the URI parser's check
    (when-not (some->> (send/origin url) second (re-matches #"[a-z0-9._-]+|\[.+\]"))
      (throw (invalid-parameters (tru "The URL must be an http or https URL with a host."))))
    ;; the decoded path, since some servers decode `%2F` and `%5C` before they resolve dot segments
    (when (some #{"." ".."} (str/split (or (.getPath uri) "") #"[/\\]"))
      (throw (invalid-parameters (tru "A path segment of the URL can''t be . or ..."))))))

(defn- host-message []
  (tru "The scheme and host of the URL must be literal or come from variables."))

(defn- after-host-block?
  "Whether `token` is an optional block whose text starts with `/`, `?` or `#`."
  [token]
  (and (lib/parsed-optional-param? token)
       (let [first-token (first (:args token))]
         (and (string? first-token) (boolean (re-find #"^[/?#]" first-token))))))

(defn- url-template-error
  "What [[render-request]] refuses in the URL template `url` whatever the values, or nil: a value other than a
  variable in the scheme and host of its [[sample-url]], or a literal scheme and host that [[check-url]] refuses. The
  sample leaves out each [[after-host-block?]], since what follows one is in the host when it is left out."
  [url]
  (let [{:keys [s values]} (sample-url (remove after-host-block? (tokens url)))
        end                (host-end s)
        in-host            (filter (fn [[_ _ start]] (< start end)) values)]
    (cond
      (some (fn [[ns-key]] (not= :variables ns-key)) in-host)
      (host-message)

      ;; the rendered URL starts with this scheme and host, and the rest of it can't change them
      (empty? in-host)
      (try
        (check-url (subs s 0 end))
        nil
        (catch ExceptionInfo e
          (ex-message e))))))

(mu/defn request-template-errors
  "What [[render-request]] refuses in `request-template` whatever the values, by the path of each part, or nil: a
  template that doesn't parse or names an unknown placeholder, a GET with a body, a `graphql` query that names a known
  placeholder or isn't valid GraphQL, what [[header-errors]] finds, and what [[url-template-error]] refuses."
  [{:keys [method url headers body] :as request-template} :- ::http-request.schema/request-template]
  (let [parse-errors (template-errors (template-entries request-template))
        body-type    (body-type-key body)]
    (not-empty
     (merge
      (when (and (= :get (method-key method)) (not= :none body-type))
        {[:body] (tru "A GET request can''t have a body.")})
      (when-let [message (when (= :graphql body-type) (graphql-query-error (:query body)))]
        {[:body :query] message})
      (header-errors headers)
      (when-not (contains? parse-errors [:url])
        (some->> (url-template-error url) (hash-map [:url])))
      parse-errors))))

(mu/defn write-reason
  "Why a result of `request-template`, whose placeholders are `names`, can't be kept, or nil: it sends an idempotency
  key or writes, by its method or as a GraphQL mutation or subscription, and a kept result would answer a second write
  without sending it."
  [{:keys [method body]} :- ::http-request.schema/request-template
   names                 :- [:maybe [:map-of :keyword [:set :string]]]]
  (cond
    (seq (:request names))
    (tru "A request that sends {0}, an idempotency key, can''t cache its result." "{{request.id}}")

    (#{:put :patch :delete} (method-key method))
    (tru "A {0} request writes, so it can''t cache its result." method)

    (and (= :graphql (body-type-key body)) (graphql-writes? (:query body)))
    (tru "A GraphQL mutation or subscription writes, so it can''t cache its result.")))

;;; --------------------------------------------------- Rendering --------------------------------------------------

(defn- lookup
  "The value of the placeholder `token` in `ctx`, or nil."
  [ctx token]
  (let [[ns-key placeholder-name] (placeholder token)
        value                     (get-in ctx [ns-key placeholder-name])]
    ;; never left out like a missing parameter: a request without its credentials or base URL is a misconfiguration
    (when (and (nil? value) (#{:variables :secrets} ns-key))
      (throw (send/error 400 "not-configured" (tru "{0} is not set." (str "{{" (:k token) "}}")))))
    value))

(defn- encode-for-url
  "`s`, the value of a placeholder in namespace `ns-key`, as it goes in a URL after the text `before`: as it is for
  [[raw-url-namespaces]] before a `?`, else url-encoded."
  [ns-key s before]
  (if (and (raw-url-namespaces ns-key) (not (str/includes? before "?")))
    s
    ;; `+` too, which a query string would decode as a space
    (str/replace (codec/url-encode s) "+" "%2B")))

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
        (:s (render-template template-tokens #(lookup ctx %) raw))))))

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
                   ;; no header name: a viewer gets this error, and the definition is the admin's
                   (throw (invalid-parameters (tru "A value sent in a request header can''t contain a line break."))))
                 [(u/qualified-name k) s])))
        (keep-entries #(render-value % ctx) headers)))

(defn- render-url [url query ctx]
  (let [{base :s values :values} (render-template (tokens url) #(lookup ctx %) encode-for-url)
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
    ;; again on the rendered URL, since a variable can hold `:` or `/` and so move the end of the host
    (when (some (fn [[ns-key _ start]] (and (not (raw-url-namespaces ns-key)) (< start end))) values)
      (throw (invalid-parameters (host-message))))
    (check-url url)
    url))

(defn- fill-body
  "`body` with its template strings filled in: by `value` in a JSON value and in a `graphql` body's variables, leaving
  out what it makes `::missing`, by `entries` in a form, and by `text` in a text body."
  [body value entries text]
  (case (body-type-key body)
    :json    (update body :content #(let [v (walk-json value %)] (when-not (= ::missing v) v)))
    :form    (update body :content entries)
    :text    (update body :content text)
    :graphql (m/update-existing body :variables #(walk-json value %))
    body))

(defn- render-body
  "`body`, of type `body-type`, filled in, as a string, or nil for no body. A `graphql` body's query goes in as written,
  and its `variables` key only when it has variables."
  [body-type body ctx]
  (let [value                             #(render-value % ctx)
        text                              #(:s (render-template (tokens %) (partial lookup ctx) raw))
        {:keys [content query variables]} (fill-body body value #(keep-entries value %) text)]
    (case body-type
      :none    nil
      :json    (json/encode content)
      :form    (form-string content)
      :text    content
      :graphql (json/encode (cond-> {"query" query} variables (assoc "variables" variables)))
      (throw (invalid-parameters (tru "Unknown body type {0}." (name body-type)))))))

(mu/defn render-request
  "`request-template`, the `request` map of an HTTP action, filled in from `ctx`, the values by namespace and name, as
  `{:method :url :headers :body-bytes :content-type :secret-names}`. Throws a 400 `invalid-parameters` for
  what it can't render or send, and a 400 `not-configured` for a variable or secret `ctx` lacks."
  [{:keys [method url headers query body] :as request-template} :- ::http-request.schema/request-template
   ctx                                                          :- ::http-request.schema/render-context]
  (let [body-type (body-type-key body)]
    (when-let [[_path message] (first (request-template-errors request-template))]
      (throw (invalid-parameters message)))
    (let [headers          (render-headers headers ctx)
          content-type-key (m/find-first #(= "content-type" (u/lower-case-en %)) (keys headers))
          names            (template-names request-template)]
      {:method       (method-key method)
       :url          (render-url url query ctx)
       :headers      (dissoc headers content-type-key)
       :body-bytes   (some-> ^String (render-body body-type body ctx) (.getBytes StandardCharsets/UTF_8))
       :content-type (if content-type-key
                       (get headers content-type-key)
                       (default-content-types body-type))
       :secret-names (:secrets names)})))
