(ns metabase-enterprise.http-request.render
  "The `request` template of an HTTP action filled in from a context, in a single pass: each value goes in as data,
  encoded for its position, and is never parsed again. Also what a save refuses in a template."
  (:require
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
   (java.net URI URISyntaxException)
   (java.nio.charset StandardCharsets)))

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
  {:json "application/json"
   :form "application/x-www-form-urlencoded"
   :text "text/plain; charset=utf-8"})

;;; ----------------------------------------------- Reading templates ----------------------------------------------

(def ^:private invalid-parameters (partial send/error 400 "invalid-parameters"))

(defn- tokens
  "The string, placeholder and optional-block tokens of `template`. Throws a 400 for a template that doesn't parse."
  [template]
  (try
    (lib/parse-parameters template false)
    (catch Exception e
      (throw (invalid-parameters (tru "Invalid template {0}: {1}" (pr-str template) (ex-message e)))))))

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

(defn- header-errors
  "The errors of `headers`, a map of header name to template, by path: a name that isn't an HTTP token (RFC 9110), and a
  template with a CR or LF."
  [headers]
  ;; every name, those whose value is missing included: the HTTP client writes names as they are, so a CR or LF in one
  ;; would add headers of its own, and `Host ` would get past the sender's drop of `Host`
  (into {}
        (keep (fn [[k template]]
                (let [header-name (u/qualified-name k)]
                  (cond
                    (not (re-matches #"[!#$%&'*+.^_`|~0-9A-Za-z-]+" header-name))
                    [[:headers k] (tru "The header name {0} isn''t an HTTP token." (pr-str header-name))]

                    (and (string? template) (re-find #"[\r\n]" template))
                    [[:headers k] (header-line-break-message k)]))))
        headers))

(defn- content-entries
  "The `[path template]` of each string in `content`, the content of a body, `path` being the keys that lead to it."
  [path content]
  (cond
    (string? content)     [[path content]]
    (map? content)        (mapcat (fn [[k v]] (content-entries (conj path k) v)) content)
    (sequential? content) (mapcat (fn [i v] (content-entries (conj path i) v)) (range) content)))

(defn- template-entries
  "The `[path template]` of every template string of `request-template`: its URL, header and query values, and the
  strings of its body's content."
  [{:keys [url headers query body]}]
  (filter (comp string? second)
          (concat [[[:url] url]]
                  (for [[k v] headers] [[:headers k] v])
                  (for [[k v] query] [[:query k] v])
                  (content-entries [:body :content] (:content body)))))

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
  "The namespaces whose values go in a URL as they are before its query, so an env value can be a base URL and a secret
  a path."
  #{:env :secrets})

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
  "What [[render-request]] refuses in the URL template `url` whatever the values, or nil: a value other than an env
  value in the scheme and host of its [[sample-url]], or a literal scheme and host that [[check-url]] refuses. The
  sample leaves out each [[after-host-block?]], since what follows one is in the host when it is left out."
  [url]
  (let [{:keys [s values]} (sample-url (remove after-host-block? (tokens url)))
        end                (host-end s)
        in-host            (filter (fn [[_ _ start]] (< start end)) values)]
    (cond
      (some (fn [[ns-key]] (not= :env ns-key)) in-host)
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
  template that doesn't parse or names an unknown placeholder, a GET with a body, what [[header-errors]] finds, and
  what [[url-template-error]] refuses."
  [{:keys [method url headers body] :as request-template} :- ::http-request.schema/request-template]
  (let [parse-errors (template-errors (template-entries request-template))]
    (not-empty
     (merge
      (when (and (= :get (method-key method)) (not= :none (body-type-key body)))
        {[:body] (tru "A GET request can''t have a body.")})
      (header-errors headers)
      (when-not (contains? parse-errors [:url])
        (some->> (url-template-error url) (hash-map [:url])))
      parse-errors))))

;;; --------------------------------------------------- Rendering --------------------------------------------------

(defn- lookup
  "The value of the placeholder `token` in `ctx`, or nil."
  [ctx token]
  (let [[ns-key placeholder-name] (placeholder token)
        value                     (get-in ctx [ns-key placeholder-name])]
    ;; never left out like a missing parameter: a request without its credentials or base URL is a misconfiguration
    (when (and (nil? value) (#{:env :secrets} ns-key))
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
    ;; again on the rendered URL, since an env value can hold `:` or `/` and so move the end of the host
    (when (some (fn [[ns-key _ start]] (and (not (raw-url-namespaces ns-key)) (< start end))) values)
      (throw (invalid-parameters (host-message))))
    (check-url url)
    url))

(defn- render-body
  "`body`, of type `body-type`, filled in, as a string, or nil for no body."
  [body-type {:keys [content]} ctx]
  (let [value #(render-value % ctx)]
    (case body-type
      :none nil
      :json (json/encode (let [v (walk-json value content)] (when-not (= ::missing v) v)))
      :form (form-string (keep-entries value content))
      :text (:s (render-template (tokens content) #(lookup ctx %) raw))
      (throw (invalid-parameters (tru "Unknown body type {0}." (name body-type)))))))

(mu/defn render-request
  "`request-template`, the `request` map of an HTTP action, filled in from `ctx`, the values by namespace and name, as
  `{:method :url :headers :body-bytes :content-type :secret-names :env-names}`. Throws a 400 `invalid-parameters` for
  what it can't render or send, and a 400 `not-configured` for an env value or secret `ctx` lacks."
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
       :secret-names (:secrets names)
       :env-names    (:env names)})))

(def ^:private template-syntax
  "What a literal config value can't hold, since it goes into a template as text."
  #"\{\{|\}\}|\[\[|\]\]")

(defn config-value-error
  "What is wrong with `value`, the value of a config entry of an action that uses a template, or nil. A string may hold
  only literal text and `{{env.*}}` placeholders: it goes into the template as template text, so no `{{`, `}}`, `[[`
  or `]]` but those of its placeholders."
  [value]
  (when (string? value)
    (try
      (when-not (every? #(if (string? %)
                           (not (re-find template-syntax %))
                           (and (lib/parsed-param? %) (= :env (first (placeholder %)))))
                        (tokens value))
        (tru "A config value can only hold text and {0} placeholders." "{{env.*}}"))
      (catch ExceptionInfo e
        (ex-message e)))))

(defn- placeholder-text
  [ns-key placeholder-name renames]
  (str "{{" (name ns-key) "." (get-in renames [ns-key placeholder-name] placeholder-name) "}}"))

(defn- config-text
  "The template text the config value `value` puts in place of its placeholder: its literal text through `(encode
  :config s)`, and its `{{env.*}}` placeholders renamed through `renames`."
  [value renames encode]
  (when-let [error (config-value-error value)]
    (throw (invalid-parameters error)))
  (if (string? value)
    (apply str (map (fn [token]
                      (if (string? token)
                        (encode :config token)
                        (let [[ns-key placeholder-name] (placeholder token)]
                          (placeholder-text ns-key placeholder-name renames))))
                    (tokens value)))
    (encode :config (value->string value))))

(defn- fill-tokens
  "`template-tokens` as template text, as `{:s text :missing [name]}`: each `{{config.*}}` placeholder replaced by the
  [[config-text]] of its value in `config`, each other placeholder renamed through `renames`. An optional block is left
  out when a config value in it is missing, as rendering leaves it out when a value in it is."
  [template-tokens config renames encode]
  (reduce (fn [acc token]
            (cond
              (string? token)
              (update acc :s str token)

              (lib/parsed-param? token)
              (let [[ns-key placeholder-name] (placeholder token)]
                (cond
                  (not= :config ns-key)
                  (update acc :s str (placeholder-text ns-key placeholder-name renames))

                  (some? (get config placeholder-name))
                  (update acc :s str (config-text (get config placeholder-name) renames encode))

                  :else
                  (update acc :missing conj (:k token))))

              (lib/parsed-optional-param? token)
              (let [{:keys [s missing]} (fill-tokens (:args token) config renames encode)]
                (cond-> acc
                  (empty? missing) (update :s str "[[" s "]]")))))
          {:s "" :missing []}
          template-tokens))

(defn- fill-string
  "The template `template` filled in as [[fill-tokens]] does; throws when a config value outside an optional block is
  missing."
  [template config renames encode]
  (let [{:keys [s missing]} (fill-tokens (tokens template) config renames encode)]
    (when-let [missing (seq (distinct missing))]
      (throw (invalid-parameters (tru "Missing values for {0}." (str/join ", " (map #(str "{{" % "}}") missing))))))
    s))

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
        (string? value)       (config-text value renames raw)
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

  A value goes in as rendering would put it: url-encoded in the URL, a value of its own type in a JSON body when it is
  the whole string, and as text elsewhere. A string value may hold `{{env.*}}` placeholders, which stay placeholders
  and are renamed. A missing value is left out as rendering leaves out a missing parameter: its optional block, or the
  header, query, form or JSON entry it is the whole of.

  Throws a 400 `invalid-parameters` for a template that doesn't parse, a missing value outside an optional block, and a
  value that [[config-value-error]] refuses."
  [{:keys [url headers query body] :as request-template} config renames]
  (cond-> (assoc request-template :url (fill-string url config renames encode-for-url))
    headers (assoc :headers (fill-entries headers config renames))
    query   (assoc :query (fill-entries query config renames))
    body    (assoc :body (case (some-> (:type body) u/qualified-name keyword)
                           :json (let [content (fill-json (:content body) config renames)]
                                   (assoc body :content (when-not (= ::missing content) content)))
                           :form (update body :content fill-entries config renames)
                           :text (update body :content fill-string config renames raw)
                           body))))
