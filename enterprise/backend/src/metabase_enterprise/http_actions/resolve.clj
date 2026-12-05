(ns metabase-enterprise.http-actions.resolve
  "What an HTTP action is: the check every write of one runs, the definition a template action resolves to, whether it
  can run here, and the secrets and env values it uses."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.http-actions.definition :as definition]
   [metabase-enterprise.http-actions.parameter :as parameter]
   [metabase-enterprise.http-actions.providers :as providers]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.actions.core :as actions :refer [errors-summary]]
   [metabase.actions.schema :as actions.schema]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn- slot-names
  "The name each of `slots`, a provider's secret or env slots, reads, by slot: the one `bindings` binds it to, else
  its own."
  [slots bindings]
  (let [bindings (definition/stringify-keys bindings)]
    (into {} (map (fn [{:keys [slot]}] [slot (get bindings slot slot)])) slots)))

(defn- resolve-template
  "What the template action whose definition is `definition` resolves to with `provider` and its `template`:
  `{:definition :env-defaults}`. `:definition` is an `http_action` definition: the template's request with the config
  filled in, the slots renamed to the names they read, and the action's timeout and identity in it; the template's
  parameters narrowed by the action; its response, with the action's lower TTL, or no cache when the action's `cache`
  is `false`; and the secrets and env values the request names. `:env-defaults` holds the default of each env slot the
  request reads, by the name it reads. Throws what [[http-request/fill-config]] throws."
  [definition {secret-slots :secrets env-slots :env} template]
  (let [overrides (definition/stringify-keys (:parameters definition))
        config    (merge (into {}
                               (keep (fn [{:keys [slug default]}] (when (some? default) [slug default])))
                               (:config template))
                         (definition/stringify-keys (:config definition)))
        env-names (slot-names env-slots (:env definition))
        own-value (fn [k] (if (some? (get definition k)) (get definition k) (get template k)))
        request   (cond-> (http-request/fill-config (:request template)
                                                    config
                                                    {:secrets (slot-names secret-slots (:secrets definition))
                                                     :env     env-names})
                    (some? (own-value :timeout_ms))    (assoc :timeout_ms (own-value :timeout_ms))
                    (some? (own-value :sign_identity)) (assoc :sign_identity (own-value :sign_identity)))
        names     (http-request/template-names request)]
    {:definition   {:parameters (mapv #(parameter/narrow % (get overrides (:slug %))) (:parameters template))
                    :secrets    (vec (sort (:secrets names)))
                    :env        (vec (sort (:env names)))
                    :request    request
                    :response   (case (:cache definition)
                                  nil   (:response template)
                                  false (dissoc (:response template) :cache)
                                  (assoc (:response template) :cache (:cache definition)))}
     :env-defaults (into {}
                         (keep (fn [{:keys [slot default]}]
                                 (let [env-name (env-names slot)]
                                   (when (and default (contains? (:env names) env-name))
                                     [env-name default]))))
                         env-slots)}))

(defn- with-response-defaults
  "`definition`, an `http_action` definition, with the response [[http-request/effective-response]] gives it."
  [{:keys [request response] :as definition}]
  (if-let [response (http-request/effective-response request response)]
    (assoc definition :response response)
    definition))

(defn- not-configured
  "A 400 `not-configured` with `message`, whose data carries `errors`, the refusal [[validate!]] answers with, and
  `more`."
  [message errors more]
  (ex-info message (merge {:status-code 400 :error-code "not-configured" :definition-errors errors} more)))

(defn- unresolved [errors]
  (not-configured (tru "The template action doesn''t resolve to a valid definition: {0}" (errors-summary errors)) errors nil))

(defn- check-resolves!
  "Throws [[unresolved]] when there are `problems`, `[path message]`."
  [problems]
  (when (seq problems)
    (throw (unresolved (definition/errors problems)))))

(defn- resolve-template-action
  "[[resolve-action]] of an action of type `http_action_provider` whose definition is `definition`."
  [definition]
  (let [path [:http_action_provider]]
    (check-resolves! (definition/schema-problems ::http-actions.schema/http-action-provider definition path))
    (let [template-ref (:template definition)
          template     (providers/template template-ref)
          provider     (providers/provider (first (str/split template-ref #"/")))]
      (when-not template
        (let [message (tru "The template {0} is unknown." template-ref)]
          (throw (not-configured message {:http_action_provider.template message} {:unknown-template true}))))
      (check-resolves! (definition/template-problems definition provider template))
      (let [resolved (try
                       (resolve-template definition provider template)
                       (catch ExceptionInfo e
                         (throw (unresolved {:http_action_provider.config (ex-message e)}))))]
        (check-resolves! (definition/own-problems path (:definition resolved)))
        (update resolved :definition with-response-defaults)))))

(defn resolve-action
  "What the HTTP `action` resolves to, `{:definition :env-defaults}`: for an `http_action` its own definition with the
  defaults of its response's body, as [[http-request/effective-response]] says, and no env defaults; for a template
  action, as [[resolve-template]] says. Throws a 400 `not-configured` for an action whose row holds no definition,
  which only a write past the write functions leaves; for an `http_action` whose definition [[validate!]] would
  refuse, which an import without the data apps feature stores unchecked; and for a template action whose template
  is unknown or doesn't resolve to a valid definition. The data of the error holds the errors by the key of their
  path as `:definition-errors`, and `:unknown-template` for an unknown template."
  [action]
  (let [k          (definition/definition-key action)
        definition (get action k)]
    (cond
      (nil? definition)
      (let [message (tru "An action of type {0} needs its {1}." (u/qualified-name (:type action)) (name k))]
        (throw (not-configured message {k message} nil)))

      (= :http_action k)
      (let [errors (definition/errors (definition/own-problems [k] definition))]
        (when (seq errors)
          (throw (not-configured (tru "The definition of this HTTP action is invalid: {0}" (errors-summary errors))
                                 errors
                                 nil)))
        {:definition (with-response-defaults definition) :env-defaults {}})

      :else
      (resolve-template-action definition))))

(defn- try-resolve
  "[[resolve-action]] of `action`, or `{:broken message}` when it refuses the action's definition. Any other error
  propagates."
  [action]
  (try
    (resolve-action action)
    (catch ExceptionInfo e
      (if (:definition-errors (ex-data e))
        {:broken (ex-message e)}
        (throw e)))))

(defn resolve-definition
  "The effective `http_action` definition of the HTTP `action`, which running it, testing it and a data app's schema
  read: an `http_action`'s own, or the one a template action's template resolves to, its response with the defaults of
  its body. Throws what [[resolve-action]] throws."
  [action]
  (:definition (resolve-action action)))

(defn cache-ttl-seconds
  "How long the result of a call of `definition`, an effective definition as [[resolve-definition]] returns it, may be
  reused, in seconds, or nil when it is kept for none. Resolving refuses a cache on a request that writes, sends an
  idempotency key or doesn't parse; this answers nil for the first two again, so that no stored result answers a write."
  [{:keys [request] :as definition}]
  (when-let [ttl-seconds (get-in definition [:response :cache :ttl_seconds])]
    (when-let [names (http-request/template-names request)]
      (when-not (http-request/write-reason request names)
        ttl-seconds))))

;;; ------------------------------------------------- Validation ---------------------------------------------------

(defn- action-errors
  "The errors of the HTTP action `action`, by the key of their path. An unknown template is one only when `import?`
  is false."
  [action import?]
  (merge
   (definition/errors (definition/column-problems action))
   (try
     (resolve-action action)
     nil
     (catch ExceptionInfo e
       (let [{:keys [definition-errors unknown-template]} (ex-data e)]
         (cond
           (nil? definition-errors)          (throw e)
           (and import? unknown-template)    nil
           :else                             definition-errors))))))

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
  - its request is one [[metabase-enterprise.http-request.core/request-template-errors]] finds nothing wrong in
  - a response with a cache has a request that sends no `{{request.id}}` and doesn't write: not a PUT, PATCH or
    DELETE, and no GraphQL mutation or subscription, as [[metabase-enterprise.http-request.core/write-reason]] says
  - a template action whose template is known only narrows the template's parameters (limits only tighten, enum
    values only shrink, a required parameter stays required, a hidden one has a default, and one the template hides
    keeps the template's), gives a value to each
    required config entry and only literals and `{{env.*}}` placeholders in config values, binds only the provider's
    slots, only lowers the template's cache or turns it off, and resolves to a definition an `http_action` may have

  A template action whose template is unknown is refused unless `import?`, which only an import passes, as the file
  may come from a newer Metabase: its [[status]] then says it is broken. The name being unique needs other rows, so
  it doesn't check that."
  [action import?]
  (when-let [errors (not-empty (action-errors action import?))]
    (throw (invalid-action (tru "The HTTP action {0} is invalid: {1}" (pr-str (:name action)) (errors-summary errors))
                           errors))))

(defn check-draft
  "Throws what [[validate!]] throws for `draft`, an HTTP action that isn't saved, but for its name, which a draft
  needn't have."
  [draft]
  (when-let [errors (not-empty (dissoc (action-errors draft false) :name))]
    (throw (invalid-action (tru "The HTTP action is invalid: {0}" (errors-summary errors)) errors))))

(defn resolve-draft
  "What `draft`, an HTTP action that isn't saved or a saved one's map, resolves to, for the editor's resolved request and
  its detaching: `{:http_action definition :env_defaults {env-name default}}`. `:http_action` is the definition an
  `http_action` may have, and `:env_defaults` the defaults of the provider's env slots that it relies on, by the env
  name after the action's bindings, which an `http_action` has no slots for. Reads no secret or env value.
  Throws what [[validate!]] throws for `draft`, but for its name, which a draft needn't have."
  [draft]
  (check-draft draft)
  (let [{:keys [definition env-defaults]} (resolve-action draft)]
    {:http_action definition :env_defaults env-defaults}))

(defn action-parameters
  "The parameters of the HTTP `action`, computed as [[parameter/computed-parameters]] does from the definition it
  resolves to; none for a template action that doesn't resolve."
  [action]
  (parameter/computed-parameters (:definition (try-resolve action))))

;;; --------------------------------------------------- Status -----------------------------------------------------

(defn- resolved-status
  "The [[status]] of an HTTP action that [[try-resolve]] answered `resolved`, given the `set-names` and a delay of the
  `identity-errors`."
  [{:keys [definition env-defaults broken]} set-names identity-errors]
  (if broken
    {:status :broken :reasons [broken]}
    (let [unset-secrets (remove (:secrets set-names) (:secrets definition))
          unset-env     (remove #(or (contains? env-defaults %) (contains? (:env set-names) %)) (:env definition))
          reasons       (cond-> []
                          (seq unset-secrets)
                          (conj (tru "These secrets aren''t set: {0}." (str/join ", " unset-secrets)))

                          (seq unset-env)
                          (conj (tru "These env values aren''t set: {0}." (str/join ", " unset-env)))

                          (get-in definition [:request :sign_identity])
                          (into @identity-errors))]
      {:status (if (seq reasons) :needs-setup :ok) :reasons reasons})))

(mu/defn statuses :- [:sequential ::actions.schema/http-action.status]
  "The [[status]] of each of the HTTP `actions`, in order. It reads which of the names they use are set once for all of
  them, so a list of actions runs as many statements as one."
  [actions :- [:sequential :map]]
  (let [resolved  (mapv try-resolve actions)
        used      (fn [k] (into #{} (mapcat (comp k :definition)) resolved))
        set-names (http-request/set-names {:secrets (used :secrets) :env (used :env)})
        identity  (delay (http-request/identity-setup-errors))]
    (mapv #(resolved-status % set-names identity) resolved)))

(mu/defn status :- ::actions.schema/http-action.status
  "Whether the HTTP `action` can run on this instance, `{:status :reasons}`:

  - `:broken` when its row holds no definition, when it is a template action whose template is unknown, as one
    written by a newer Metabase, or that doesn't resolve to a valid definition, or when it is an `http_action` whose
    definition [[validate!]] would refuse, as one that an import without the data apps feature stored unchecked
  - `:needs-setup` when a secret or env value its definition names isn't set, an env slot with a default counting as
    set, or when it signs the user's identity and [[http-request/identity-setup-errors]] says what keeps the instance
    from it
  - `:ok` otherwise

  `:reasons` say what is wrong, one for each kind of problem, and are empty when it is ok."
  [action :- :map]
  (first (statuses [action])))

(defn with-statuses
  "`actions` with the [[status]] of each HTTP action among them as its `:status`, read as [[statuses]] reads them: no
  statement runs for a list without one."
  [actions]
  (let [http-actions (filter actions/http-type? actions)
        id->status   (zipmap (map :id http-actions) (statuses http-actions))]
    (mapv #(cond-> % (actions/http-type? %) (assoc :status (id->status (:id %)))) actions)))

;;; --------------------------------------------------- Usages -----------------------------------------------------

(defn- used-names
  "The names of the secrets and env values the HTTP action `action` uses, `{:secrets names :env names}`, with the
  `:env-defaults` of its template: those its resolved definition declares, or for a template action that doesn't
  resolve, the names it binds slots to."
  [{:keys [http_action_provider] :as action}]
  (let [{:keys [definition env-defaults]} (try-resolve action)]
    (if definition
      (assoc (select-keys definition [:secrets :env]) :env-defaults env-defaults)
      {:secrets      (vals (:secrets http_action_provider))
       :env          (vals (:env http_action_provider))
       :env-defaults {}})))

(defmethod http-request/usages :actions
  [_consumer]
  (reduce (fn [usages {:keys [id] action-name :name :as action}]
            (let [{:keys [env-defaults] :as names} (used-names action)
                  item                             (fn [kind used-name]
                                                     (let [default (when (= :env kind) (get env-defaults used-name))]
                                                       (cond-> {:id id :name action-name}
                                                         default (assoc :default default))))]
              (reduce-kv (fn [usages kind names]
                           (reduce #(update-in %1 [kind %2] (fnil conj []) (item kind %2))
                                   usages
                                   (distinct names)))
                         usages
                         (select-keys names [:secrets :env]))))
          {:secrets {} :env {}}
          (actions/unarchived-http-actions)))
