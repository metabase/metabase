(ns metabase.actions.http
  "Actions that send an HTTP request: of type `http_action`, whose request the action defines, and of type
  `http_action_provider`, which configures a template that Metabase ships. Their types, the feature they need, the check
  every write of one runs, the parameters computed from a definition, running one, and the secrets and env values they
  use."
  (:require
   [clojure.string :as str]
   [malli.error :as me]
   [metabase.actions.audit :as actions.audit]
   [metabase.actions.db :as actions.db]
   [metabase.actions.schema :as actions.schema]
   [metabase.api.common :as api]
   [metabase.http-request.core :as http-request]
   [metabase.premium-features.core :as premium-features]
   [metabase.util :as u]
   [metabase.util.humanization :as u.humanization]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.workspaces.core :as workspaces])
  (:import
   (clojure.lang ExceptionInfo)
   (java.nio.charset StandardCharsets)
   (java.time.format DateTimeFormatter DateTimeParseException)
   (java.util UUID)))

(set! *warn-on-reflection* true)

(defn http-type?
  "Whether `action-or-type`, an Action or the type of one, is an HTTP action."
  [action-or-type]
  (contains? actions.schema/http-types
             (some-> (if (map? action-or-type) (:type action-or-type) action-or-type) keyword)))

(defn check-enabled
  "Throws a 402 unless the instance has the data apps feature, which HTTP actions need: data apps and the admin test are
  their only callers."
  []
  (premium-features/assert-has-feature :data-apps (tru "HTTP actions")))

;;; ------------------------------------------------- Parameters ---------------------------------------------------

(def ^:private parameter-types
  "The Metabase parameter type of each type of typed parameter."
  {"string"   :string/=
   "enum"     :string/=
   "integer"  :number/=
   "number"   :number/=
   "boolean"  :boolean/=
   "date"     :date/single
   "datetime" :date/single})

(defn computed-parameters
  "The parameters of an Action with the `http_action` definition `http-action-map`, in the shape of the `:parameters` of
  every Action: one for each typed parameter that isn't hidden, whose id is its slug, whose name defaults to the slug
  humanized as a native query's template tag is (`deal_id` -> `Deal ID`), and whose type is the Metabase parameter
  type of its own, an enum taking its values from a static list."
  [{:keys [parameters]}]
  (into []
        (comp (remove :hidden)
              (map (fn [{:keys [slug values required] param-type :type param-name :name}]
                     (let [param-type (u/qualified-name param-type)]
                       (cond-> {:id       slug
                                :slug     slug
                                :name     (or param-name (u.humanization/name->human-readable-name :simple slug))
                                :type     (parameter-types param-type)
                                :target   [:variable [:template-tag slug]]
                                :required (boolean required)}
                         (= "enum" param-type) (assoc :values_source_type   :static-list
                                                      :values_source_config {:values values}))))))
        parameters))

;;; ------------------------------------------------- Validation ---------------------------------------------------

(defn- path-key
  "The key in the `:errors` of a refusal of `path`, keys and indexes into an Action: `:http_action.parameters[0].slug`."
  [path]
  (keyword (reduce (fn [s k]
                     (if (integer? k)
                       (str s "[" k "]")
                       (str s (when (seq s) ".") (u/qualified-name k))))
                   ""
                   path)))

(defn- schema-errors
  "The errors of `value` against `schema`, by the key of their path, `path` leading to `value`."
  [schema value path]
  (when-let [explanation (mr/explain schema value)]
    (into {}
          (map (fn [error] [(path-key (into path (:in error))) (me/error-message error)]))
          (:errors explanation))))

(defn- undeclared-error
  "The error, by its key, of the placeholders of namespace `ns-name` that `used` names and `declared` doesn't, nil when
  there are none; `declared` is the list named `list-name` at `k`."
  [k ns-name used declared list-name]
  (when-let [undeclared (seq (sort (remove (set declared) used)))]
    {k (tru "These placeholders aren''t declared in {0}: {1}."
            list-name
            (str/join ", " (map #(str "{{" ns-name "." % "}}") undeclared)))}))

(defn- url-query-names
  "The names in the literal query string of the URL template `url`."
  [url]
  (if-let [[_ query-string] (re-find #"\?([^#]*)" url)]
    (into #{} (map #(first (str/split % #"=" 2))) (str/split query-string #"&"))
    #{}))

(defn- http-action-errors
  "The errors of `http-action`, an `http_action` definition that its schema accepts, by the key of their path."
  [{:keys [parameters secrets env request]}]
  (let [request-errors (http-request/request-template-errors request)
        ;; nil when a template doesn't parse, which `request-errors` holds
        names          (try (http-request/template-names request) (catch ExceptionInfo _ nil))
        slugs          (map :slug parameters)
        both-in-query  (seq (filter (url-query-names (:url request)) (map u/qualified-name (keys (:query request)))))]
    (merge-with
     #(str %1 " " %2)
     (update-keys request-errors #(path-key (into [:http_action :request] %)))
     (when-let [repeated (seq (for [[slug n] (frequencies slugs) :when (< 1 n)] slug))]
       {:http_action.parameters (tru "Each parameter needs its own slug: {0}." (str/join ", " (sort repeated)))})
     (into {}
           (keep-indexed (fn [i parameter]
                           (when (and (:hidden parameter) (not (contains? parameter :default)))
                             [(path-key [:http_action :parameters i]) (tru "A hidden parameter needs a default.")])))
           parameters)
     (undeclared-error :http_action.parameters "params" (:params names) slugs "parameters")
     (undeclared-error :http_action.secrets "secrets" (:secrets names) secrets "secrets")
     (undeclared-error :http_action.env "env" (:env names) env "env")
     (when (seq (:config names))
       {:http_action.request (tru "Only a template uses {0} placeholders." "{{config.*}}")})
     (when both-in-query
       {:http_action.request.query (tru "The URL''s query string already has {0}." (str/join ", " (sort both-in-query)))}))))

(defn- empty-column-errors
  "The errors of the columns that the HTTP action `action` has but leaves empty, by column."
  [action]
  (let [computed (tru "An HTTP action computes its parameters from its definition.")]
    (into {}
          (keep (fn [[k message]] (when (some? (get action k)) [k message])))
          {:model_id               (tru "An HTTP action has no model.")
           :public_uuid            (tru "An HTTP action can''t be made public.")
           :parameters             computed
           :parameter_mappings     computed
           :visualization_settings computed})))

(defn- action-errors
  "The errors of the HTTP action `action`, by the key of their path."
  [action]
  (let [action-type        (keyword (:type action))
        [own-key own-schema] (if (= :http_action action-type)
                               [:http_action ::actions.schema/http-action]
                               [:http_action_provider ::actions.schema/http-action-provider])
        other-key          (if (= :http_action own-key) :http_action_provider :http_action)
        definition         (get action own-key)]
    (merge
     (schema-errors ::actions.schema/http-action.identifier (:name action) [:name])
     (empty-column-errors action)
     (when (some? (get action other-key))
       {other-key (tru "An action of type {0} has no {1}." (name action-type) (name other-key))})
     (if (nil? definition)
       {own-key (tru "An action of type {0} needs its {1}." (name action-type) (name own-key))}
       (or (schema-errors own-schema definition [own-key])
           (when (= :http_action own-key)
             (http-action-errors definition)))))))

(def checked-columns
  "The columns of an Action that [[validate!]] reads."
  #{:name :type :http_action :http_action_provider
    :model_id :public_uuid :parameters :parameter_mappings :visualization_settings})

(defn- errors-summary
  "`errors`, messages by key, as one line."
  [errors]
  (str/join "; " (for [[k message] (sort-by key errors)] (str (u/qualified-name k) ": " message))))

(defn- invalid-action
  "A 400 with `errors`, the messages by the key of their path, and `message`."
  [message errors]
  (ex-info message {:status-code 400 :errors errors}))

(defn validate!
  "Throws a 400 whose `:errors` map the path of each wrong part of `action`, an HTTP action about to be written, to what
  is wrong (`{:http_action.request.url \"...\"}`), unless:

  - its name starts with a letter and holds only letters, digits and underscores
  - it has the definition of its type, which the type's schema accepts, and not the other type's
  - it has no model, public UUID, parameters, parameter mappings or visualization settings
  - an `http_action` declares the parameters, secrets and env values its placeholders name, each parameter slug once,
    a default for each hidden parameter, no `{{config.*}}` placeholder, and no query name that its URL's query string
    has too
  - its request is one [[metabase.http-request.core/request-template-errors]] finds nothing wrong in

  The name being unique, and a template action's template existing and its parameters only narrowing the template's,
  need other rows or the templates, so it doesn't check them."
  [action]
  (when-let [errors (not-empty (action-errors action))]
    (throw (invalid-action (tru "The HTTP action {0} is invalid: {1}" (pr-str (:name action)) (errors-summary errors))
                           errors))))

(defn- check-draft
  "Throws what [[validate!]] throws for `draft`, an HTTP action that isn't saved, but for its name, which a draft
  needn't have."
  [draft]
  (when-let [errors (not-empty (dissoc (action-errors draft) :name))]
    (throw (invalid-action (tru "The HTTP action is invalid: {0}" (errors-summary errors)) errors))))

;;; -------------------------------------------------- Execution ---------------------------------------------------

(defn request-id
  "The `{{request.id}}` of a call by the user with `user-id`: a name-based UUID of `<user-id>:<client UUID>`, the client
  UUID being `client-request-id`, the `X-Metabase-Request-Id` header, when that is a canonical 8-4-4-4-12 UUID, and a
  fresh one otherwise.
  One logical submission, retried, keeps its id, and no two users share one."
  [user-id client-request-id]
  (let [client (or (when (u/uuid-string? client-request-id) (parse-uuid client-request-id))
                   (random-uuid))]
    (str (UUID/nameUUIDFromBytes (.getBytes (str user-id ":" client) StandardCharsets/UTF_8)))))

(def ^:private default-timeout-ms 10000)

(def ^:private max-string-length
  "The most characters a string parameter without a `max_length` takes."
  65536)

(defn- not-allowed []
  (ex-info (tru "This action can''t be run here.") {:status-code 403 :error-code "not-allowed"}))

(defn- check-grant
  "Throws a 403 `not-allowed` unless there is a current user and `opts` hold a grant: `:data-app` with the app, which
  has an id, or `:dev-preview` or `:admin-test`, which only the endpoints that check them set."
  [{:keys [http-grant data-app]}]
  ;; never `api/*is-superuser?*`: the public endpoints run as an admin
  (when-not (and api/*current-user-id*
                 (case http-grant
                   :data-app                  (some? (:id data-app))
                   (:dev-preview :admin-test) true
                   false))
    (throw (not-allowed))))

(defn- definition
  "The `http_action` definition that `action` runs. Throws a 400 `not-configured` for a template action, whose template
  is unknown."
  [action]
  (if (= :http_action (keyword (:type action)))
    (:http_action action)
    (throw (ex-info (tru "The template {0} is unknown." (get-in action [:http_action_provider :template]))
                    {:status-code 400 :error-code "not-configured"}))))

(defn- parses? [^DateTimeFormatter formatter value]
  (try
    (.parse formatter ^String value)
    true
    (catch DateTimeParseException _
      false)))

(defn- value-error
  "What is wrong with `value`, which isn't nil, as a value of the typed `parameter`, or nil."
  [{param-type :type lower :min upper :max :keys [max_length values]} value]
  (let [range-error #(cond
                       (and lower (< value lower)) (tru "This value must be at least {0}." (str lower))
                       (and upper (> value upper)) (tru "This value must be at most {0}." (str upper)))]
    (case (u/qualified-name param-type)
      "string"   (let [limit (or max_length max-string-length)]
                   (cond
                     (not (string? value))   (tru "This value must be a string.")
                     (> (count value) limit) (tru "This value must be at most {0} characters long." (str limit))))
      "integer"  (if (integer? value) (range-error) (tru "This value must be an integer."))
      "number"   (if (number? value) (range-error) (tru "This value must be a number."))
      "boolean"  (when-not (boolean? value) (tru "This value must be true or false."))
      "date"     (when-not (and (string? value) (parses? DateTimeFormatter/ISO_LOCAL_DATE value))
                   (tru "This value must be a date, as YYYY-MM-DD."))
      "datetime" (when-not (and (string? value) (parses? DateTimeFormatter/ISO_DATE_TIME value))
                   (tru "This value must be an ISO 8601 date and time."))
      "enum"     (when-not (some #{value} values)
                   (tru "This value must be one of {0}." (str/join ", " values))))))

(defn- parameter-error
  "What is wrong with `value`, nil meaning none, as the value of `parameter`, or nil. `path-slugs` are the slugs of the
  parameters in the URL's path."
  [{:keys [slug required] :as parameter} value path-slugs]
  (if (nil? value)
    (when required (tru "This value is required."))
    (or (value-error parameter value)
        (when (and (= "" value) (path-slugs slug))
          (tru "This value can''t be empty, as it goes in the URL''s path.")))))

(defn- parameter-values
  "The values of the typed `parameters` of a definition whose request is `request-template`, by slug: those of
  `request-parameters`, the caller's values by slug, a nil one counting as none, with defaults filled in.

  Throws a 400 `not-configured` naming each hidden parameter whose fixed value is wrong: missing though required, or
  refused by the same checks as a caller's value. Otherwise throws a 400 `invalid-parameters` whose `:errors` say, by
  slug, what is wrong: a key no parameter has, a value for a hidden parameter, a missing required value, a value its
  parameter refuses, or an empty string for a parameter in the URL's path, which would make an empty path segment."
  [parameters request-template request-parameters]
  (let [slugs          (into #{} (map :slug) parameters)
        path-slugs     (http-request/path-parameter-names request-template)
        unknown-errors (into {}
                             (keep #(when-not (slugs %) [% (tru "No parameter has this slug.")]))
                             (keys request-parameters))
        [values errors misconfigured]
        (reduce (fn [[values errors misconfigured] {:keys [slug hidden] :as parameter}]
                  (let [sent  (get request-parameters slug)
                        value (if (or hidden (nil? sent)) (:default parameter) sent)
                        error (parameter-error parameter value path-slugs)]
                    (cond
                      (and hidden (contains? request-parameters slug))
                      [values (assoc errors slug (tru "This value is fixed and can''t be set.")) misconfigured]

                      (and hidden error) [values errors (assoc misconfigured slug error)]
                      error              [values (assoc errors slug error) misconfigured]
                      (nil? value)       [values errors misconfigured]
                      :else              [(assoc values slug value) errors misconfigured])))
                [{} unknown-errors {}]
                parameters)]
    (when (seq misconfigured)
      (throw (ex-info (tru "The fixed values of hidden parameters are wrong: {0}" (errors-summary misconfigured))
                      {:status-code 400 :error-code "not-configured"})))
    (when (seq errors)
      (throw (ex-info (tru "The parameters are invalid: {0}" (errors-summary errors))
                      {:status-code 400 :error-code "invalid-parameters" :errors errors})))
    values))

(defn- current-user
  "The current user as an identity request names them: `groups` are the names of their groups."
  []
  (let [{:keys [id email first_name last_name]} @api/*current-user*]
    {:id         id
     :email      email
     :first_name first_name
     :last_name  last_name
     :groups     (actions.db/user-group-names id)}))

(defn- send-request!
  "Render `request-template` from `ctx`, send it with the identity of `user` when it says so, and return the `result` of
  the response `response-spec` maps it to. `identity-claims` are the app, action and request id the identity names.
  `trace`, a volatile or nil, gets the rendered request, the values to mask, and then the raw response, as each comes."
  [request-template response-spec ctx secrets user identity-claims trace]
  (let [rendered      (http-request/render-request request-template ctx)
        secret-values (map :value (vals secrets))
        _             (when trace (vswap! trace assoc :rendered rendered :mask-values secret-values))
        identity      (when (:sign_identity request-template)
                        (http-request/sign-identity (merge identity-claims
                                                           {:user   user
                                                            :method (:method rendered)
                                                            :url    (:url rendered)})))
        _             (when (and trace identity)
                        (vswap! trace #(-> % (assoc :identity identity) (update :mask-values conj identity))))
        send-opts     (cond-> {:timeout-ms (:timeout_ms request-template default-timeout-ms)
                               :secrets    secrets}
                        identity (assoc :identity-header identity))
        response      (http-request/send! rendered send-opts)]
    (when trace (vswap! trace assoc :response response))
    (:result (http-request/map-response response-spec response secret-values))))

(def ^:private viewer-messages
  "What a user who isn't an admin reads in place of the message of an error with each code, which names what is set up
  or missing on the instance: a secret, an env value, a host or a template."
  {"not-configured"   (deferred-tru "This action isn''t set up on this instance.")
   "host-not-allowed" (deferred-tru "This action calls a host that this instance doesn''t allow.")})

(defn- client-error
  "`e`, an error with an `:error-code`, as the execute endpoints answer it: `{message, error-code, upstream-status?,
  errors?}`, the message of [[viewer-messages]] for a user who isn't an admin."
  [^ExceptionInfo e]
  (let [{:keys [error-code] :as data} (ex-data e)
        message (if-let [generic (and (not api/*is-superuser?*) (viewer-messages error-code))]
                  (str generic)
                  (ex-message e))]
    ;; `e` is the cause for the server log; the API error handling sends no cause of a non-500 error
    (ex-info message
             (-> (select-keys data [:status-code :error-code :upstream-status :errors])
                 (assoc :message message :response/keys #{:upstream-status}))
             e)))

(defn- execute-traced!
  "[[execute!]], recording in `trace`, a volatile or nil, what [[send-request!]] records."
  [action request-parameters {:keys [http-grant data-app client-request-id] :as opts} trace]
  (check-enabled)
  (check-grant opts)
  (try
    (let [{:keys [parameters request response]} (definition action)
          values     (parameter-values parameters request request-parameters)
          user       (current-user)
          id         (request-id (:id user) (when (= :data-app http-grant) client-request-id))
          names      (http-request/template-names request)
          secrets    (http-request/secret-values (:secrets names))
          ctx        {:params  values
                      :user    (update-keys user u/qualified-name)
                      :env     (http-request/env-values (:env names))
                      :secrets (update-vals secrets :value)
                      :request {"id" id}
                      :app     {"slug" (:slug data-app) "entity_id" (:entity_id data-app)}
                      :action  {"entity_id" (:entity_id action)}
                      :config  {}}
          supplied   (select-keys values (keys request-parameters))]
      (actions.audit/with-audited-execution
        {:action       :http-action/execute
         :action-id    (:id action)
         :dashboard-id (:dashboard-id opts)
         :database-id  nil
         :user-id      (:id user)
         :context      (:context opts :action-execute)
         :native?      false
         :template     {:type :internal, :action :http-action/execute, :action-id (:id action)}
         :inputs       (if (seq supplied) [supplied] [])}
        (constantly nil)
        (send-request! request response ctx secrets user
                       {:app (:slug data-app) :action (:entity_id action) :request-id id}
                       trace)))
    (catch ExceptionInfo e
      (throw (if (:error-code (ex-data e)) (client-error e) e)))))

(defn execute!
  "Run the HTTP `action` with `request-parameters`, the caller's values by parameter slug, and return the `result`
  fields its response declares, by name. `opts` are those of [[metabase.actions.execution/execute-action!]].

  The call runs only under the grant in `:http-grant` that the endpoint that checked it set: `:data-app`, with the app
  in `:data-app`, `:dev-preview` or `:admin-test`. Under `:data-app`, the `X-Metabase-Request-Id` header in
  `:client-request-id` makes the [[request-id]]; the others get a fresh one per call. Each call that gets past its
  parameters records one audit row.

  Throws a 402 without the data apps feature, and otherwise an `ex-info` with `{:status-code :error-code}` and
  `:upstream-status` or `:errors` where they apply: a 403 `not-allowed` without a grant, a 400 `invalid-parameters`, a
  400 `not-configured` or `host-not-allowed`, whose message is generic for a user who isn't an admin, or an upstream
  error of [[metabase.http-request.core/send!]] or [[metabase.http-request.core/map-response]]."
  [action request-parameters opts]
  (execute-traced! action request-parameters opts nil))

(defn- utf-8-string ^String [^bytes body-bytes]
  (String. body-bytes StandardCharsets/UTF_8))

(defn- traced-run
  "What a test run shows of `trace`, as [[send-request!]] recorded it, and of `outcome`, its result or error: the
  request with the headers [[http-request/send!]] sends, the raw response when one arrived, every value to mask masked."
  [{:keys [rendered identity response mask-values]} outcome]
  (http-request/mask
   (cond-> (assoc outcome :request {:method  (u/upper-case-en (name (:method rendered)))
                                    :url     (:url rendered)
                                    :headers (http-request/request-headers rendered identity)
                                    :body    (some-> (:body-bytes rendered) utf-8-string)})
     response (assoc :response {:status    (:status response)
                                :headers   (:headers response)
                                :body      (utf-8-string (:body-bytes response))
                                :truncated (:truncated? response)}))
   mask-values))

(mu/defn test-http-action! :- ::actions.schema/http-action.test-run
  "Run the HTTP `action`, saved or a draft without an `:id`, with `request-parameters`, and show what happened on the
  wire: the request as sent, the raw response when one arrived, and the `result` fields, or the `error`, `{message,
  error-code}`, when the request failed once rendered. Every value of a secret it uses, and the identity it sends, is
  masked.

  It backs the test of an action in its editor, which needs the upstream's real status, headers and body to write the
  response paths. [[execute!]], and [[metabase.actions.execution/execute-action!]] above it, return only the result,
  as app code calls them, so this runs the same steps, with the same grant check, and keeps what they saw.

  Only a caller that has checked that the current user is a superuser passes `opts` with `{:http-grant :admin-test}`;
  without that grant, or without a current user, it throws a 403 `not-allowed`. A draft is checked next, as
  [[validate!]] checks a write, but for its name. Throws what [[execute!]] throws when the request can't be rendered,
  and a 400 on a workspace instance, which runs no action."
  [action             :- [:or ::actions.schema/action ::actions.schema/http-action.draft]
   request-parameters :- [:maybe ::actions.schema/execute-parameter-values]
   ;; any keyword, so that another grant is refused here rather than by this schema, which production doesn't check
   opts               :- [:maybe [:map {:closed true}
                                  [:http-grant {:optional true} [:maybe :keyword]]]]]
  (when-not (= :admin-test (:http-grant opts))
    (throw (not-allowed)))
  (workspaces/check-not-in-workspace-mode! "Actions")
  (when-not (:id action)
    (check-draft action))
  (let [trace   (volatile! nil)
        outcome (try
                  {:result (execute-traced! action request-parameters opts trace)}
                  (catch ExceptionInfo e
                    (if (and (:rendered @trace) (:error-code (ex-data e)))
                      {:error (select-keys (ex-data e) [:message :error-code])}
                      (throw e))))]
    (traced-run @trace outcome)))

;;; --------------------------------------------------- Usages -----------------------------------------------------

(defn- used-names
  "The names of the secrets and env values the HTTP action `action` uses, as `{:secrets names :env names}`: those an
  `http_action` declares, or those a template action binds its slots to. A template's slots read the names they have
  unless an action binds them, which resolving the template tells."
  [{:keys [http_action http_action_provider] :as action}]
  (if (= :http_action (keyword (:type action)))
    {:secrets (:secrets http_action) :env (:env http_action)}
    {:secrets (vals (:secrets http_action_provider)) :env (vals (:env http_action_provider))}))

(defmethod http-request/usages :actions
  [_consumer]
  (reduce (fn [usages {:keys [id] action-name :name :as action}]
            (reduce-kv (fn [usages kind names]
                         (reduce #(update-in %1 [kind %2] (fnil conj []) {:id id :name action-name})
                                 usages
                                 (distinct names)))
                       usages
                       (used-names action)))
          {:secrets {} :env {}}
          (actions.db/unarchived-http-actions)))
