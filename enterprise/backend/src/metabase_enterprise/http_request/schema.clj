(ns metabase-enterprise.http-request.schema
  "Malli schemas for the http-request module."
  (:require
   [malli.core :as mc]
   [malli.util :as mut]
   [metabase-enterprise.http-request.path :as path]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::name
  "The name a template refers to a secret or an env value by, as `{{secrets.<name>}}` or `{{env.<name>}}`."
  [:and
   [:string {:max 254}]
   ;; `(?![\s\S])` rather than `$`, which also matches before a trailing newline, or `\z`, which JSON Schema lacks
   [:re {:error/message "must start with a letter and hold only letters, digits and underscores"}
    #"^[A-Za-z][A-Za-z0-9_]*(?![\s\S])"]])

(mr/def ::origin
  "An origin, `scheme://host[:port]`, with scheme http or https and no path."
  [:re {:error/message "must be an origin, scheme://host[:port], with scheme http or https and no path"}
   #"(?i)\Ahttps?://[^/\s:?#@]+(?::\d{1,5})?\z"])

(mr/def ::allowed-hosts
  "The origins a secret may be sent to, at least one."
  [:sequential {:min 1} ::origin])

(mr/def ::root-url
  "The root of an API, which a template appends `/<path>` to: an [[::origin]] and an optional path, with no empty
  segment, no trailing `/`, and no query or fragment."
  [:re {:error/message "must be scheme://host[:port][/path], with scheme http or https, no trailing slash and no query"}
   #"(?i)\Ahttps?://[^/\s:?#@]+(?::\d{1,5})?(?:/[^/\s?#]+)*\z"])

(mr/def ::env.update
  "An HttpRequestEnv by its `id` with the columns to change, each optional."
  [:map {:closed true}
   [:id         ms/PositiveInt]
   [:name       {:optional true} ::name]
   [:value      {:optional true} :string]
   [:creator_id {:optional true} [:maybe ::lib.schema.id/user]]
   [:created_at {:optional true} ms/TemporalInstant]
   [:updated_at {:optional true} ms/TemporalInstant]])

(mr/def ::secret.update
  ;; the description in the properties, which the merge keeps, rather than a docstring, which would leave the env's
  (mut/merge ::env.update
             [:map {:closed      true
                    :description "An HttpRequestSecret by its `id` with the columns to change, each optional."}
              [:value         {:optional true} ms/NonBlankString]
              [:allowed_hosts {:optional true} ::allowed-hosts]]))

(defn- create-schema
  "What creating a row takes: the columns of `update-schema` but the `id` and the timestamps, those named `required`
  no longer optional."
  [update-schema required]
  (mut/required-keys (reduce mut/dissoc update-schema [:id :created_at :updated_at]) required))

(mr/def ::secret.create
  "What creating an HttpRequestSecret takes: its name, value and allowed hosts, and maybe its creator."
  (create-schema ::secret.update [:name :value :allowed_hosts]))

(mr/def ::env.create
  "What creating an HttpRequestEnv takes: its name and value, and maybe its creator."
  (create-schema ::env.update [:name :value]))

(mr/def ::secret
  "An HttpRequestSecret as selected from the app DB: every column but the value, which only
  [[metabase-enterprise.http-request.core/secret-values]] reads."
  (mut/dissoc ::secret.update :value))

(mr/def ::env
  "An HttpRequestEnv as selected from the app DB: every column of `:http_request_env`."
  ::env.update)

(mr/def ::template-key
  "A key of a map of an HTTP request template, as JSON decodes it."
  [:or :keyword :string])

(mr/def ::body
  "The body of an HTTP request template, by `type`: `json` with any JSON value but null as its `content`, `form` with a
  map of name to template, `text` with one template, `graphql` with a `query`, sent as written, and optional
  `variables`, a JSON object filled in as a `json` body's content is, or `none`."
  [:multi {:dispatch (fn [body] (some-> (when (map? body) (:type body)) u/qualified-name))}
   ["json" [:map {:closed true}
            [:type    [:= "json"]]
            [:content [:and [:fn {:error/message "a json body needs content"} some?] ::lib.schema.common/open-json]]]]
   ["form" [:map {:closed true}
            [:type    [:= "form"]]
            [:content [:map-of ::template-key :string]]]]
   ["text" [:map {:closed true}
            [:type    [:= "text"]]
            [:content :string]]]
   ["graphql" [:map {:closed true}
               [:type      [:= "graphql"]]
               [:query     ms/NonBlankString]
               [:variables {:optional true} ::lib.schema.common/open-json.object]]]
   ["none" [:map {:closed true}
            [:type [:= "none"]]]]
   [::mc/default [:fn {:error/message "a body needs a type: json, form, text, graphql or none" :json-schema {:not {}}}
                  (constantly false)]]])

(mr/def ::request-template
  "The `request` of an HTTP action: its method and URL, and its optional headers, query, body, timeout in milliseconds
  and whether it sends the user's identity. The `url`, header and query values, and the strings of the body are
  templates, which the renderer fills in."
  [:map {:closed true}
   [:method        [:enum "GET" "POST" "PUT" "PATCH" "DELETE"]]
   [:url           ms/NonBlankString]
   [:headers       {:optional true} [:map-of ::template-key :string]]
   [:query         {:optional true} [:map-of ::template-key :string]]
   [:body          {:optional true} ::body]
   [:timeout_ms    {:optional true} [:int {:min 1 :max 30000}]]
   [:sign_identity {:optional true} :boolean]])

(mr/def ::render-context
  "The values a request template's placeholders take, by namespace (`:params`, `:user`, ...) and name: text, a number,
  a boolean or a list of them, or nil for none."
  [:map-of :keyword [:map-of :string [:maybe [:or :string number? :boolean
                                              [:sequential [:or :string number? :boolean]]]]]])

(def ^:private result-scalar-types
  ["string" "integer" "number" "boolean" "json"])

(mr/def ::result-field
  "A field of the `result` of a response: its type alone, which reads the top-level field of the result field's name,
  or `{type, path?}`, `path` being where in the response body to read it; an `enum` has its `values`."
  [:multi {:dispatch (fn [field]
                       (if (string? field)
                         ::type-alone
                         (some-> (when (map? field) (:type field)) u/qualified-name)))}
   [::type-alone (into [:enum] result-scalar-types)]
   ["enum"       [:map {:closed true}
                  [:type   [:= "enum"]]
                  [:path   {:optional true} ::path/path]
                  [:values [:sequential {:min 1} :string]]]]
   [::mc/default [:map {:closed true}
                  [:type (into [:enum] result-scalar-types)]
                  [:path {:optional true} ::path/path]]]])

(mr/def ::failure-condition
  "A condition that makes a response with a success status a failure. `{path}` matches when the path finds a value that
  isn't missing, null, `false`, `\"\"`, `[]` or `{}`; `{path, equals}` when it finds a value that equals `equals` as
  JSON; `{path, absent: true}` when it finds nothing or a null."
  [:and
   [:map {:closed true}
    [:path   ::path/path]
    [:equals {:optional true} ::lib.schema.common/open-json]
    [:absent {:optional true} [:= true]]]
   [:fn {:error/message "a condition has equals or absent, not both"}
    #(not (and (contains? % :equals) (contains? % :absent)))]])

(def max-cache-ttl-seconds
  "The longest an HTTP action may keep a result: an hour."
  3600)

(mr/def ::cache
  "How long the `result` of a success may be reused, in seconds: at most [[max-cache-ttl-seconds]]."
  [:map {:closed true}
   [:ttl_seconds [:int {:min 1 :max max-cache-ttl-seconds}]]])

(mr/def ::response
  "The `response` of an HTTP action: the statuses that count as success (any 2xx by default), the path of the error
  message in an error body, the conditions that make a success status a failure, the `result` fields that reach
  the caller, by name, and how long a result may be reused, none being kept without a `cache`."
  [:map {:closed true}
   [:success_status {:optional true} [:sequential {:min 1} [:int {:min 100 :max 599}]]]
   [:error_message  {:optional true} ::path/path]
   [:failure_when   {:optional true} [:sequential ::failure-condition]]
   [:result         {:optional true} [:map-of ::template-key ::result-field]]
   [:cache          {:optional true} ::cache]])

(mr/def ::identity-request
  "What [[metabase-enterprise.http-request.core/sign-identity]] signs: the user, and the request their identity goes with."
  [:map {:closed true}
   [:user       [:map {:closed true}
                 [:id         ::lib.schema.id/user]
                 [:email      ms/NonBlankString]
                 [:first_name {:optional true} [:maybe :string]]
                 [:last_name  {:optional true} [:maybe :string]]
                 [:groups     {:description "the names of the user's Metabase groups"} [:sequential :string]]
                 [:tenant_id  {:optional true :description "the id of the user's Tenant"} [:maybe ms/PositiveInt]]]]
   [:method     :keyword]
   [:url        :string]
   [:app        {:optional true :description "the slug of the data app that sends the request"} [:maybe :string]]
   [:action     {:optional true :description "the entity id of the action"} [:maybe :string]]
   [:request-id :string]])
