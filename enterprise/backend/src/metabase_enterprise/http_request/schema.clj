(ns metabase-enterprise.http-request.schema
  "Malli schemas for the http-request module."
  (:require
   [malli.core :as mc]
   [malli.util :as mut]
   [metabase-enterprise.http-request.path :as path]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::name
  "The name a template refers to a secret or a variable by, as `{{secrets.<name>}}` or `{{variables.<name>}}`."
  [:and
   [:string {:max 254}]
   ;; `(?![\s\S])` rather than `$`, which also matches before a trailing newline, or `\z`, which JSON Schema lacks
   [:re {:error/message "must start with a letter and hold only letters, digits and underscores"}
    #"^[A-Za-z][A-Za-z0-9_]*(?![\s\S])"]])

(mr/def ::names
  "Names of secrets or variables, as a set or a sequence."
  [:or [:set :string] [:sequential :string]])

(mr/def ::origin
  "An origin, `scheme://host[:port]`, with scheme http or https and no path."
  [:re {:error/message "must be an origin, scheme://host[:port], with scheme http or https and no path"}
   #"(?i)\Ahttps?://[^/\s:?#@]+(?::\d{1,5})?\z"])

(mr/def ::allowed-hosts
  "The origins a secret may be sent to, at least one."
  [:sequential {:min 1} ::origin])

(mr/def ::variable.update
  "An HttpRequestVariable by its `id` with the columns to change, each optional."
  [:map {:closed true}
   [:id         ms/PositiveInt]
   [:name       {:optional true} ::name]
   [:value      {:optional true} [:maybe :string]]
   [:creator_id {:optional true} [:maybe ::lib.schema.id/user]]
   [:created_at {:optional true} ms/TemporalInstant]
   [:updated_at {:optional true} ms/TemporalInstant]])

(mr/def ::secret.update
  ;; the description in the properties, which the merge keeps, rather than a docstring, which would leave the variable's
  (mut/merge ::variable.update
             [:map {:closed      true
                    :description "An HttpRequestSecret by its `id` with the columns to change, each optional."}
              [:value         {:optional true} ms/NonBlankString]
              [:allowed_hosts {:optional true} [:sequential ::origin]]]))

(defn- create-schema
  "What creating a row takes: the columns of `update-schema` but the `id` and the timestamps, those named `required`
  no longer optional."
  [update-schema required]
  (mut/required-keys (reduce mut/dissoc update-schema [:id :created_at :updated_at]) required))

(defn- of-service
  "`schema` with the entity id of the service a row belongs to, which no update changes."
  [schema]
  (mut/merge schema [:map [:service_entity_id ms/NanoIdString]]))

(mr/def ::secret.create
  "What creating an HttpRequestSecret takes: its service, name, value and allowed hosts, and its creator."
  (of-service (create-schema ::secret.update [:name :value :allowed_hosts])))

(mr/def ::variable.create
  "What creating an HttpRequestVariable takes: its service, name and value, and its creator."
  (of-service (create-schema ::variable.update [:name :value])))

(mr/def ::secret
  "An HttpRequestSecret as selected from the app DB: every column but the value, which only
  [[metabase-enterprise.http-request.core/secret-values]] reads."
  (of-service (mut/dissoc ::secret.update :value)))

(mr/def ::variable
  "An HttpRequestVariable as selected from the app DB: every column of `:http_request_variable`."
  (of-service ::variable.update))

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
  "The request an HTTP action runs, its own merged with its service's: its method and URL, and its optional headers,
  query, body, timeout in milliseconds and whether it sends the user's identity. The `url`, header and query values,
  and the strings of the body are templates, which the renderer fills in."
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

(mr/def ::failure-condition.value
  "A JSON value that a failure condition's `equals` compares the response's value with: any but null, though a list or
  an object in it may hold nulls."
  [:or
   :string
   :boolean
   :keyword
   number?
   [:sequential [:maybe [:ref ::failure-condition.value]]]
   [:map-of :any [:maybe [:ref ::failure-condition.value]]]])

(mr/def ::failure-condition
  "A condition that makes a response with a success status a failure. `{path}` matches when the path finds a value that
  isn't missing, null, `false`, `\"\"`, `[]` or `{}`; `{path, equals}` when it finds a value that equals `equals` as
  JSON; `{path, absent: true}` when it finds nothing or a null."
  [:and
   [:map {:closed true}
    [:path   ::path/path]
    [:equals {:optional true} ::failure-condition.value]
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

(mr/def ::service.name
  "The name of an HTTP service."
  [:string {:min 1 :max 254}])

(mr/def ::service.builtin
  "The key of a built-in service, the name of its file."
  [:re #"\A[a-z][a-z0-9_]*\z"])

(mr/def ::service.secret
  "The details of a secret of a service, which only add to what its actions and request use: a description, and the
  origins the form that sets it starts with."
  [:map {:closed true}
   [:name          ::name]
   [:description   {:optional true} [:maybe :string]]
   [:allowed_hosts {:optional true} ::allowed-hosts]])

(mr/def ::service.variable
  "The details of a variable of a service, which only add to what its actions and request use: a description, and
  the default its actions use while the instance hasn't set it."
  [:map {:closed true}
   [:name        ::name]
   [:description {:optional true} [:maybe :string]]
   [:default     {:optional true} :string]])

(mr/def ::service.request
  "The part of the request that every action of a service sends: the root of its URL, its headers, its timeout in
  milliseconds and whether it sends the user's identity. Each action adds its method, the path after the root, its
  query and body, and its own headers."
  (mut/select-keys ::request-template [:url :headers :timeout_ms :sign_identity]))

(mr/def ::service.definition
  "What a service sets up for its actions: the details of some of its secrets and variables, its part of the
  request, and how its actions read the response, which each action may override."
  [:map {:closed true}
   [:secrets   {:optional true} [:maybe [:sequential ::service.secret]]]
   [:variables {:optional true} [:maybe [:sequential ::service.variable]]]
   [:request   ::service.request]
   [:response  {:optional true} [:maybe ::response]]])

(mr/def ::service.update
  "An HttpService by its `id` with the columns to change, each optional. The definition columns are checked by the
  write functions, which answer each problem by its path."
  [:map {:closed true}
   [:id          ms/PositiveInt]
   [:entity_id   {:optional true} ms/NanoIdString]
   [:name        {:optional true} ::service.name]
   [:description {:optional true} [:maybe :string]]
   [:builtin     {:optional true} [:maybe ::service.builtin]]
   [:secrets     {:optional true} [:maybe [:sequential :map]]]
   [:variables   {:optional true} [:maybe [:sequential :map]]]
   [:request     {:optional true} :map]
   [:response    {:optional true} [:maybe :map]]
   [:created_at  {:optional true} ms/TemporalInstant]
   [:updated_at  {:optional true} ms/TemporalInstant]])

(mr/def ::service.create
  "What creating an HttpService takes: its name and its part of the request, and maybe the rest of its columns."
  (create-schema ::service.update [:name :request]))

(mr/def ::service
  "An HttpService as selected from the app DB."
  (mut/merge (mut/required-keys ::service.update [:entity_id :name :request])
             [:map [:worktree_id {:optional true} ms/PositiveInt]]))

(mr/def ::service.synced-item
  "A service as remote sync lists it."
  [:map {:closed true}
   [:id   ms/PositiveInt]
   [:name :string]])

(mr/def ::external-service
  "An HttpService as serialization writes it: its definition columns as JSON objects, which its write functions check,
  saying where they are wrong."
  [:map {:closed true}
   [:entity_id   ms/NanoIdString]
   [:name        ::service.name]
   [:description {:optional true} [:maybe :string]]
   [:secrets     {:optional true} [:maybe [:sequential ::lib.schema.common/open-json.object]]]
   [:variables   {:optional true} [:maybe [:sequential ::lib.schema.common/open-json.object]]]
   [:request     ::lib.schema.common/open-json.object]
   [:response    {:optional true} [:maybe ::lib.schema.common/open-json.object]]
   [:serdes/meta {:optional true} ::models.schema/external-meta]])

(mr/def ::identity-request
  "What [[metabase-enterprise.http-request.identity/sign-identity]] signs: the user, and the request their identity
  goes with."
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
