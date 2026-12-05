(ns metabase-enterprise.http-actions.impl
  "Actions that send an HTTP request: of type `http_action`, whose request the action defines, and of type
  `http_action_provider`, which configures a template that Metabase ships. The check every write of one runs and the
  check of the providers of templates, the definition a template action resolves to, the parameters computed from a
  definition, running one, from the result cache when it declares one, within each user's upstream budget and unless
  its upstream asked to wait, whether one can run here, and the secrets and env values they use."
  (:require
   [clojure.string :as str]
   [malli.error :as me]
   [metabase-enterprise.http-actions.cache :as http-cache]
   [metabase-enterprise.http-actions.db :as http-actions.db]
   [metabase-enterprise.http-actions.providers :as providers]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.actions.core :as actions :refer [check-enabled errors-summary]]
   [metabase.actions.schema :as actions.schema]
   [metabase.api.common :as api]
   [metabase.global-system.system :as system]
   [metabase.util :as u]
   [metabase.util.humanization :as u.humanization]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.throttle :as u.throttle]
   [metabase.workspaces.core :as workspaces])
  (:import
   (clojure.lang ExceptionInfo)
   (com.google.common.cache Cache CacheBuilder)
   (java.nio.charset StandardCharsets)
   (java.time Duration)
   (java.time.format DateTimeFormatter DateTimeParseException)
   (java.util UUID)))

(set! *warn-on-reflection* true)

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

(def ^:private max-string-length
  "The most characters a string parameter without a `max_length` takes."
  65536)

(def ^:private max-list-items
  "The most items a list parameter without a `max_items` takes."
  100)

(defn- parses? [^DateTimeFormatter formatter value]
  (try
    (.parse formatter ^String value)
    true
    (catch DateTimeParseException _
      false)))

(defn- value-error
  "What is wrong with `value`, which isn't nil, as a value of the typed `parameter`, or nil. The items of a list are
  checked as values of its `items`, a null item too, and the first item that fails is the one the message names."
  [{param-type :type lower :min upper :max :keys [max_length values items min_items max_items]} value]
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
                   (tru "This value must be one of {0}." (str/join ", " values)))
      "list"     (if-not (sequential? value)
                   (tru "This value must be a list.")
                   (let [limit (or max_items max-list-items)]
                     (cond
                       (> (count value) limit)
                       (tru "This list can hold at most {0} items." (str limit))

                       (and min_items (< (count value) min_items))
                       (tru "This list must hold at least {0} items." (str min_items))

                       :else
                       (first (keep-indexed (fn [i item]
                                              (when-let [message (value-error items item)]
                                                (tru "Item {0}: {1}" (str (inc i)) message)))
                                            value))))))))

(defn- default-error
  "What is wrong with the `default` of the typed `parameter`, as a value its own limits and values refuse, or nil."
  [{:keys [default] :as parameter}]
  (when (some? default)
    (value-error parameter default)))

(defn- min-items-error
  "What is wrong with the `min_items` of the typed `parameter`, or nil: more than its `max_items`, or than
  [[max-list-items]] without one, so that no value could hold enough items."
  [{:keys [min_items max_items]}]
  (when (and min_items (> min_items (or max_items max-list-items)))
    (if max_items
      (tru "min_items can''t be more than max_items.")
      (tru "min_items can''t be more than {0} without max_items." (str max-list-items)))))

(defn computed-parameters
  "The parameters of an Action with the `http_action` definition `http-action-map`, in the shape of the `:parameters` of
  every Action: one for each typed parameter that isn't hidden, whose id is its slug, whose name defaults to the slug
  humanized as a native query's template tag is (`deal_id` -> `Deal ID`), and whose type is the Metabase parameter
  type of its own, an enum taking its values from a static list. A list has the type of its items, and takes several
  values."
  [{:keys [parameters]}]
  (into []
        (comp (remove :hidden)
              (map (fn [{:keys [slug required items] param-type :type param-name :name :as parameter}]
                     (let [list?      (= "list" (u/qualified-name param-type))
                           value-type (u/qualified-name (if list? (:type items) param-type))
                           values     (:values (if list? items parameter))]
                       (cond-> {:id       slug
                                :slug     slug
                                :name     (or param-name (u.humanization/name->human-readable-name :simple slug))
                                :type     (parameter-types value-type)
                                :target   [:variable [:template-tag slug]]
                                :required (boolean required)}
                         list?                 (assoc :isMultiSelect true)
                         (= "enum" value-type) (assoc :values_source_type   :static-list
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

(defn- repeated
  "The values that `values` holds more than once, sorted and joined, or nil."
  [values]
  (when-let [twice (seq (for [[v n] (frequencies values) :when (< 1 n)] v))]
    (str/join ", " (sort twice))))

(defn- cache-error
  "Why `request`, whose placeholders are `names`, can't have its result kept, or nil: it sends an idempotency key,
  which means \"do this once\", or it writes, by its method or as a GraphQL mutation or subscription, and a kept result
  would answer a second write without sending it."
  [{:keys [method body]} names]
  (let [method (u/upper-case-en (u/qualified-name method))]
    (cond
      (seq (:request names))
      (tru "A request that sends {0}, an idempotency key, can''t cache its result." "{{request.id}}")

      (contains? #{"PUT" "PATCH" "DELETE"} method)
      (tru "A {0} request writes, so it can''t cache its result." method)

      (and (= "graphql" (some-> (:type body) u/qualified-name)) (http-request/graphql-writes? (:query body)))
      (tru "This query has the word mutation or subscription outside braces, so it counts as a write, which can''t cache its result. If it only reads, rename the operation, variable, fragment or type with that name."))))

(defn- http-action-errors
  "The errors of `definition`, an `http_action` definition that its schema accepts, by the key of their path, `path`
  leading to `definition`. `config` holds the slugs of the config entries of a template checked as an `http_action`,
  which its `{{config.*}}` placeholders must name; nil for an `http_action`, which has none."
  [path {:keys [parameters secrets env request response]} config]
  (let [k              #(path-key (into path %&))
        request-errors (http-request/request-template-errors request)
        ;; nil when a template doesn't parse, which `request-errors` holds
        names          (try (http-request/template-names request) (catch ExceptionInfo _ nil))
        slugs          (map :slug parameters)
        both-in-query  (seq (filter (url-query-names (:url request)) (map u/qualified-name (keys (:query request)))))]
    (merge-with
     #(str %1 " " %2)
     (update-keys request-errors #(path-key (into (conj path :request) %)))
     (when-let [twice (repeated slugs)]
       {(k :parameters) (tru "Each parameter needs its own slug: {0}." twice)})
     (into {}
           (keep-indexed (fn [i parameter]
                           (when (and (:hidden parameter) (not (contains? parameter :default)))
                             [(k :parameters i) (tru "A hidden parameter needs a default.")])))
           parameters)
     (into {}
           (keep-indexed (fn [i parameter]
                           (when-let [message (min-items-error parameter)]
                             [(k :parameters i :min_items) message])))
           parameters)
     (into {}
           (keep-indexed (fn [i parameter]
                           (when-let [message (default-error parameter)]
                             [(k :parameters i :default) message])))
           parameters)
     (undeclared-error (k :parameters) "params" (:params names) slugs "parameters")
     (undeclared-error (k :secrets) "secrets" (:secrets names) secrets "secrets")
     (undeclared-error (k :env) "env" (:env names) env "env")
     (when-let [twice (repeated config)]
       {(k :config) (tru "Each config entry needs its own slug: {0}." twice)})
     (if config
       (undeclared-error (k :config) "config" (:config names) config "config")
       (when (seq (:config names))
         {(k :request) (tru "Only a template uses {0} placeholders." "{{config.*}}")}))
     (when both-in-query
       {(k :request :query) (tru "The URL''s query string already has {0}." (str/join ", " (sort both-in-query)))})
     (when-let [message (and (:cache response) (cache-error request names))]
       {(k :response :cache) message}))))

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

(defn- definition-errors
  "The errors of `definition` as the definition of an `http_action`, by the key of their path, `path` leading to it."
  [path definition]
  (or (schema-errors ::http-actions.schema/http-action definition path)
      (http-action-errors path definition nil)))

;;; ------------------------------------------------- Templates ----------------------------------------------------

(def ^:private limit-types
  "The parameter types each limit an action may narrow applies to."
  {:max_length #{"string"}
   :min        #{"integer" "number"}
   :max        #{"integer" "number"}
   :values     #{"enum"}
   :items      #{"list"}
   :min_items  #{"list"}
   :max_items  #{"list"}})

(defn- limit-messages
  "What `override`, a narrowing of the limits of the template's `limits`, which are those of a typed parameter or of the
  items of a list of type `limit-type`, loosens: a limit it raises or values it adds. `prefix` is what the messages
  put before the name of a limit: `items.` for those of a list's items."
  [prefix limit-type
   {:keys [min max values] :as limits}
   {override-min :min override-max :max override-length :max_length override-values :values}]
  (let [length (:max_length limits max-string-length)]
    (remove nil?
            [(when (and override-length (= "string" limit-type) (> override-length length))
               (tru "{0}max_length can only lower the template''s {1}." prefix (str length)))
             (when (and override-min (contains? (limit-types :min) limit-type) min (< override-min min))
               (tru "{0}min can only raise the template''s {1}." prefix (str min)))
             (when (and override-max (contains? (limit-types :max) limit-type) max (> override-max max))
               (tru "{0}max can only lower the template''s {1}." prefix (str max)))
             (when (and override-values (= "enum" limit-type) (not-every? (set values) override-values))
               (tru "{0}values can only keep some of the template''s: {1}." prefix (str/join ", " values)))])))

(defn- merge-override
  "The typed `parameter` of a template narrowed by `override`, the `items` of a list merged into the template's."
  [parameter override]
  (cond-> (merge parameter override)
    (map? (:items override)) (assoc :items (merge (:items parameter) (:items override)))))

(defn- loosening-messages
  "What `override` does to the template's typed `parameter` besides narrowing it: a limit for another type, a limit it
  loosens or values it adds, a list's items made more or fewer than the template allows, a required parameter made
  optional, a hidden one shown or given a default, or a parameter hidden without a default."
  [{param-type :type :as parameter}
   {override-min-items :min_items override-max-items :max_items override-items :items :as override}]
  (let [param-type (u/qualified-name param-type)
        merged     (merge parameter override)
        max-items  (:max_items parameter max-list-items)]
    (concat
     (for [k     [:max_length :min :max :values :items :min_items :max_items]
           :when (and (contains? override k) (not (contains? (limit-types k) param-type)))]
       (tru "{0} doesn''t apply to a parameter of type {1}." (name k) param-type))
     (limit-messages "" param-type parameter override)
     (when (= "list" param-type)
       (concat
        (when (map? override-items)
          (limit-messages "items." (u/qualified-name (get-in parameter [:items :type])) (:items parameter) override-items))
        (remove nil?
                [(when (and override-max-items (> override-max-items max-items))
                   (tru "max_items can only lower the template''s {0}." (str max-items)))
                 (when (and override-min-items (:min_items parameter) (< override-min-items (:min_items parameter)))
                   (tru "min_items can only raise the template''s {0}." (str (:min_items parameter))))])))
     (remove nil?
             [(when (and (:required parameter) (false? (:required override)))
                (tru "The template requires this parameter."))
              (when (and (:hidden parameter) (or (false? (:hidden override)) (contains? override :default)))
                (tru "The template hides this parameter, which fixes its value."))
              (when (and (:hidden merged) (not (contains? merged :default)))
                (tru "A hidden parameter needs a default."))]))))

(defn- override-errors
  "The errors of `overrides`, how a template action narrows the template's typed `parameters`, by slug, by the key of
  their path: an override of no parameter, one that doesn't only narrow, a narrowed parameter its schema refuses, a
  narrowed list whose `min_items` [[min-items-error]] refuses, and a default that the narrowed parameter's own limits
  or values refuse."
  [parameters overrides]
  (let [slug->parameter (into {} (map (juxt :slug identity)) parameters)]
    (apply merge
           (for [[slug override] overrides
                 :let            [path [:http_action_provider :parameters slug]]]
             (if-let [parameter (slug->parameter slug)]
               (let [merged (merge-override parameter override)]
                 (if-let [messages (seq (loosening-messages parameter override))]
                   {(path-key path) (str/join " " messages)}
                   (or (schema-errors ::http-actions.schema/http-action.parameter merged path)
                       (some->> (min-items-error merged) (hash-map (path-key (conj path :min_items))))
                       (some->> (default-error merged) (hash-map (path-key (conj path :default)))))))
               {(path-key path) (tru "The template has no parameter {0}." slug)})))))

(defn- config-value-message
  "What is wrong with `value`, nil meaning none, as the value of the template's config `entry`, or nil: missing though
  required, holding more than text and `{{env.*}}` placeholders, holding placeholders in an entry that isn't a string,
  or refused as a value of the entry's type. A string without placeholders is checked as the text it stands for, its
  escapes read."
  [{:keys [required] entry-type :type :as entry} value]
  (if (nil? value)
    (when required
      (tru "This config entry needs a value."))
    (or (http-request/config-value-error value)
        (if-not (string? value)
          (value-error entry value)
          (if-some [text (http-request/literal-text value)]
            (value-error entry text)
            (when-not (= "string" (u/qualified-name entry-type))
              (tru "Only a string config entry can hold {0} placeholders." "{{env.*}}")))))))

(defn- config-errors
  "The errors of `config`, a template action's config values by slug, against `entries`, the template's config, by the
  key of their path: a value of no entry, and what [[config-value-message]] finds in the value of each entry or its
  default."
  [entries config]
  (let [slugs (into #{} (map :slug) entries)]
    (apply merge
           (concat
            (for [slug  (keys config)
                  :when (not (contains? slugs slug))]
              {(path-key [:http_action_provider :config slug]) (tru "The template has no config entry {0}." slug)})
            (for [{:keys [slug] :as entry} entries
                  :let  [message (config-value-message entry (get config slug (:default entry)))]
                  :when message]
              {(path-key [:http_action_provider :config slug]) message})))))

(defn- binding-errors
  "The errors of `bindings`, slot names to the names they read instead, at `k` of a template action, naming a slot
  that none of `slots`, the provider's, has, with `message`, a function of the slot name."
  [k slots bindings message]
  (let [slot-names (into #{} (map :slot) slots)]
    (into {}
          (keep (fn [slot]
                  (when-not (contains? slot-names slot)
                    [(path-key [:http_action_provider k slot]) (message slot)])))
          (keys bindings))))

(defn- stringify-keys
  "`m` with its keys, keywords as JSON decodes them, as strings."
  [m]
  (update-keys m u/qualified-name))

(defn- cache-override-error
  "What is wrong with `cache`, how a template action narrows the cache of its template, whose own is `template-cache`,
  or nil: a TTL on a template that keeps no result, or one above the template's. Whether a call only reads is the
  template's to say."
  [template-cache cache]
  (when (map? cache)
    (cond
      (nil? template-cache)
      (tru "The template doesn''t cache its result, so an action that uses it can''t.")

      (> (:ttl_seconds cache) (:ttl_seconds template-cache))
      (tru "ttl_seconds can only lower the template''s {0}." (str (:ttl_seconds template-cache))))))

(defn- template-errors
  "The errors of `definition`, a template action's, against `provider` and its `template`, by the key of their path:
  what [[override-errors]], [[config-errors]], [[binding-errors]] and [[cache-override-error]] find."
  [{:keys [parameters config secrets env cache]} provider template]
  (merge
   (override-errors (:parameters template) (stringify-keys parameters))
   (config-errors (:config template) (stringify-keys config))
   (binding-errors :secrets (:secrets provider) (stringify-keys secrets)
                   #(tru "The provider has no secret slot {0}." %))
   (binding-errors :env (:env provider) (stringify-keys env)
                   #(tru "The provider has no variable slot {0}." %))
   (some->> (cache-override-error (get-in template [:response :cache]) cache)
            (hash-map :http_action_provider.cache))))

(defn- slot-names
  "The name each of `slots`, a provider's secret or env slots, reads, by slot: the one `bindings` binds it to, else
  its own."
  [slots bindings]
  (let [bindings (stringify-keys bindings)]
    (into {} (map (fn [{:keys [slot]}] [slot (get bindings slot slot)])) slots)))

(defn- resolve-template
  "What the template action whose definition is `definition` resolves to with `provider` and its `template`, which
  [[template-errors]] finds nothing wrong in: `{:definition :env-defaults}`. `:definition` is an `http_action`
  definition: the template's request with the config values filled in and the slots renamed to the names they read,
  the action's timeout and identity, else the template's, in it; the template's parameters narrowed by the action;
  the template's response, with the action's lower TTL, or without a cache when the action's `cache` is `false`; and
  the secrets and env values the request names. `:env-defaults` holds the default of each env slot that has one and
  that the request reads, by the name it reads.

  Throws what [[http-request/fill-config]] throws."
  [definition {secret-slots :secrets env-slots :env} template]
  (let [overrides (stringify-keys (:parameters definition))
        config    (merge (into {}
                               (keep (fn [{:keys [slug default]}] (when (some? default) [slug default])))
                               (:config template))
                         (stringify-keys (:config definition)))
        env-names (slot-names env-slots (:env definition))
        own-value (fn [k] (if (some? (get definition k)) (get definition k) (get template k)))
        request   (cond-> (http-request/fill-config (:request template)
                                                    config
                                                    {:secrets (slot-names secret-slots (:secrets definition))
                                                     :env     env-names})
                    (some? (own-value :timeout_ms))    (assoc :timeout_ms (own-value :timeout_ms))
                    (some? (own-value :sign_identity)) (assoc :sign_identity (own-value :sign_identity)))
        names     (http-request/template-names request)]
    {:definition   {:parameters (mapv #(merge-override % (get overrides (:slug %))) (:parameters template))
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

(defn- definition-key
  "The column that holds the definition of the HTTP `action`."
  [action]
  (if (= :http_action (keyword (:type action))) :http_action :http_action_provider))

(defn- missing-definition-message [action]
  (tru "An action of type {0} needs its {1}." (name (:type action)) (name (definition-key action))))

(defn- resolution
  "What the HTTP action `action` resolves to: `{:missing-definition message}` for one whose row holds no definition,
  which only a write past the write functions leaves; `{:definition :env-defaults}`, as [[resolve-template]] says,
  for an `http_action` its own definition and no defaults; `{:invalid-definition errors}`, by the key of their path,
  for an `http_action` whose definition [[validate!]] would refuse, which an import without the data apps feature
  stores unchecked; `{:unknown-template template-ref}` for a template action whose template is unknown; or
  `{:errors errors}`, by the key of their path, for one whose definition doesn't narrow its template or doesn't resolve
  to a definition an `http_action` may have. The definition's response has the defaults of its body, as
  [[http-request/effective-response]] says."
  [{definition :http_action_provider :as action}]
  (cond
    (nil? (get action (definition-key action)))
    {:missing-definition (missing-definition-message action)}

    (= :http_action (keyword (:type action)))
    (if-let [errors (not-empty (definition-errors [:http_action] (:http_action action)))]
      {:invalid-definition errors}
      {:definition (with-response-defaults (:http_action action)) :env-defaults {}})

    :else
    (let [template-ref (:template definition)
          template     (when (string? template-ref) (providers/template template-ref))]
      (if-not template
        {:unknown-template template-ref}
        (let [provider (providers/provider (first (str/split template-ref #"/")))]
          (if-let [errors (not-empty (template-errors definition provider template))]
            {:errors errors}
            (try
              (let [resolved (resolve-template definition provider template)]
                (if-let [errors (not-empty (definition-errors [:http_action_provider] (:definition resolved)))]
                  {:errors errors}
                  (update resolved :definition with-response-defaults)))
              (catch ExceptionInfo e
                {:errors {:http_action_provider.config (ex-message e)}}))))))))

(defn- unknown-template-message [template-ref]
  (tru "The template {0} is unknown." template-ref))

(defn- invalid-definition-message [errors]
  (tru "The definition of this HTTP action is invalid: {0}" (errors-summary errors)))

(defn- unresolved-message [errors]
  (tru "The template action doesn''t resolve to a valid definition: {0}" (errors-summary errors)))

(defn- action-errors
  "The errors of the HTTP action `action`, by the key of their path. An unknown template is one only when `import?`
  is false."
  [action import?]
  (let [action-type (keyword (:type action))
        own-key     (definition-key action)
        other-key   (if (= :http_action own-key) :http_action_provider :http_action)
        definition  (get action own-key)]
    (merge
     (schema-errors ::http-actions.schema/http-action.identifier (:name action) [:name])
     (empty-column-errors action)
     (when (some? (get action other-key))
       {other-key (tru "An action of type {0} has no {1}." (name action-type) (name other-key))})
     (cond
       (nil? definition)
       {own-key (missing-definition-message action)}

       (= :http_action own-key)
       (definition-errors [:http_action] definition)

       :else
       (or (schema-errors ::http-actions.schema/http-action-provider definition [own-key])
           (let [{:keys [errors] :as resolved} (resolution action)]
             (cond
               errors
               errors

               (and (contains? resolved :unknown-template) (not import?))
               {:http_action_provider.template (unknown-template-message (:unknown-template resolved))})))))))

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
    DELETE, and no `graphql` query that [[metabase-enterprise.http-request.core/graphql-writes?]] says writes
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

(defn- check-draft
  "Throws what [[validate!]] throws for `draft`, an HTTP action that isn't saved, but for its name, which a draft
  needn't have."
  [draft]
  (when-let [errors (not-empty (dissoc (action-errors draft false) :name))]
    (throw (invalid-action (tru "The HTTP action is invalid: {0}" (errors-summary errors)) errors))))

(defn provider-errors
  "The errors of `provider`, a provider of templates, by the key of their path, or nil: what its schema refuses, a slot
  name or template id it repeats, and in each template what [[validate!]] refuses in an `http_action` with the
  template's parameters and request that declares the provider's slots, `{{config.*}}` placeholders naming the
  template's config entries instead of being refused. An undeclared `{{secrets.*}}` or `{{env.*}}` placeholder is keyed
  by the template, as `templates[0].secrets`."
  [{:keys [secrets env templates] :as provider}]
  (or (schema-errors ::http-actions.schema/provider provider [])
      (let [secret-slots (map :slot secrets)
            env-slots    (map :slot env)]
        (not-empty
         (apply merge
                (when-let [twice (repeated secret-slots)]
                  {:secrets (tru "Each secret slot needs its own name: {0}." twice)})
                (when-let [twice (repeated env-slots)]
                  {:env (tru "Each variable slot needs its own name: {0}." twice)})
                (when-let [twice (repeated (map :id templates))]
                  {:templates (tru "Each template needs its own id: {0}." twice)})
                (map-indexed (fn [i {:keys [parameters request response config]}]
                               (http-action-errors [:templates i]
                                                   {:parameters parameters
                                                    :secrets    secret-slots
                                                    :env        env-slots
                                                    :request    request
                                                    :response   response}
                                                   (mapv :slug config)))
                             templates))))))

;;; ------------------------------------------ Upstream budget and hold --------------------------------------------

(defn new-upstream-budget
  "A budget of at most 60 calls of HTTP actions per user in any minute that the upstream answers: the calls not
  answered from a stored entry."
  []
  (u.throttle/make-per-key-throttler :user-id :attempts-threshold 60 :attempt-ttl-ms 60000))

(def ^:private upstream-budget
  "The [[new-upstream-budget]] of this process."
  (system/mutable-component-handle ::upstream-budget new-upstream-budget))

(defn upstream-budget-handle
  "The [[metabase.global-system.mutable-component/MutableComponentHandle]] for the upstream budget of calls of HTTP
  actions, a [[new-upstream-budget]]."
  []
  upstream-budget)

(defn new-upstream-holds
  "A cache from the id of each HTTP action held back, as its upstream asked, to the [[http-cache/now-nanos]] at which
  its hold ends. An entry outlives the longest hold, the most [[http-request/map-response]] gives."
  []
  (.. (CacheBuilder/newBuilder)
      (expireAfterWrite (Duration/ofSeconds http-request/max-retry-after-seconds))
      (build)))

(def ^:private upstream-holds
  "The [[new-upstream-holds]] of this process."
  (system/mutable-component-handle ::upstream-holds new-upstream-holds))

(defn upstream-holds-handle
  "The [[metabase.global-system.mutable-component/MutableComponentHandle]] for the HTTP actions held back as their
  upstream asked, a [[new-upstream-holds]]."
  []
  upstream-holds)

(defn- too-many-requests
  "A 429 `too-many-requests` with `message`, saying to retry in `retry-after` seconds, for a call refused before it
  reached the upstream, which records no audit row."
  [message retry-after]
  (ex-info message {:status-code                429
                    :error-code                 "too-many-requests"
                    :retry-after                retry-after
                    :metabase.actions.audit/unrecorded? true}))

(defn check-upstream-hold!
  "Throws a 429 `too-many-requests`, with the seconds left as `:retry-after`, while the HTTP `action` is held back
  because its upstream asked to wait. Never under the admin test, `opts` being [[execute!]]'s."
  [action {:keys [http-grant]}]
  (when-not (= :admin-test http-grant)
    (when-let [ends (.getIfPresent ^Cache @upstream-holds (:id action))]
      (let [left (- ends (http-cache/now-nanos))]
        (when (pos? left)
          (let [seconds (long (Math/ceil (/ left 1e9)))]
            (throw (too-many-requests
                    (tru "The service this action calls asked to wait. Try again in {0} seconds." seconds)
                    seconds))))))))

(defn charge-upstream-budget!
  "Count a call that the upstream answers, one not answered from a stored entry, against the current user's upstream
  budget. Throws a 429 `too-many-requests` with `:retry-after` once it is spent. Never under the admin test, `opts`
  being [[execute!]]'s."
  [{:keys [http-grant]}]
  (when-not (= :admin-test http-grant)
    (try
      (u.throttle/check-per-key @upstream-budget api/*current-user-id*)
      (catch ExceptionInfo e
        (let [seconds (u.throttle/retry-after-seconds e)]
          (throw (too-many-requests
                  (tru "You made more than 60 calls in a minute that reach the services HTTP actions call. Try again in {0} seconds."
                       seconds)
                  seconds)))))))

(defn- hold-upstream!
  "Hold the HTTP `action` back for `seconds`, as its upstream asked. Never under the admin test, `opts` being
  [[execute!]]'s."
  [action {:keys [http-grant]} seconds]
  (when (and (pos? seconds) (not= :admin-test http-grant))
    (.put ^Cache @upstream-holds (:id action) (+ (http-cache/now-nanos) (* seconds 1000000000)))))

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

(defn- resolve!
  "The [[resolution]] of the HTTP `action`, `{:definition :env-defaults}`. Throws a 400 `not-configured` for an action
  whose row holds no definition, for an `http_action` whose definition is invalid, which an import without the data
  apps feature stores unchecked, and for a template action whose template is unknown or doesn't resolve."
  [action]
  (let [{:keys [missing-definition invalid-definition unknown-template errors] :as resolved} (resolution action)]
    (cond
      missing-definition
      (throw (ex-info missing-definition {:status-code 400 :error-code "not-configured"}))

      invalid-definition
      (throw (ex-info (invalid-definition-message invalid-definition) {:status-code 400 :error-code "not-configured"}))

      (contains? resolved :unknown-template)
      (throw (ex-info (unknown-template-message unknown-template) {:status-code 400 :error-code "not-configured"}))

      errors
      (throw (ex-info (unresolved-message errors) {:status-code 400 :error-code "not-configured"}))

      :else
      resolved)))

(defn resolve-definition
  "The effective `http_action` definition of the HTTP `action`, which running it, testing it and a data app's schema
  read: an `http_action`'s own, or the one a template action's template resolves to, its response with the defaults of
  its body. Throws a 400 `not-configured` for an action whose row holds no definition, and for a template action whose
  template is unknown or doesn't resolve to a valid definition."
  [action]
  (:definition (resolve! action)))

(defn cache-ttl-seconds
  "How long the result of a call of `definition`, an effective definition as [[resolve-definition]] returns it, may be
  reused, in seconds, or nil when it is kept for none: also when its request writes, sends an idempotency key or doesn't
  parse, which a save refuses with a cache but a row written before that check, or past it, may hold."
  [{:keys [request] :as definition}]
  (when-let [ttl-seconds (get-in definition [:response :cache :ttl_seconds])]
    (when-let [names (try (http-request/template-names request) (catch ExceptionInfo _ nil))]
      (when-not (cache-error request names)
        ttl-seconds))))

(defn resolve-draft
  "What `draft`, an HTTP action that isn't saved or a saved one's map, resolves to, for the editor's resolved request and
  its detaching: `{:http_action definition :env_defaults {env-name default}}`. `:http_action` is the definition an
  `http_action` may have, and `:env_defaults` the defaults of the provider's env slots that it relies on, by the env
  name after the action's bindings, which an `http_action` has no slots for. Reads no secret or env value.
  Throws what [[validate!]] throws for `draft`, but for its name, which a draft needn't have."
  [draft]
  (check-draft draft)
  (let [{:keys [definition env-defaults]} (resolve! draft)]
    {:http_action definition :env_defaults env-defaults}))

(defn- parameter-error
  "What is wrong with `value`, nil meaning none, as the value of `parameter`, or nil. `path-slugs` are the slugs of the
  parameters in the URL's path."
  [{:keys [slug required] :as parameter} value path-slugs]
  (if (nil? value)
    (when required (tru "This value is required."))
    (or (value-error parameter value)
        (when (and (or (= "" value) (and (sequential? value) (= "" (str/join "," value)))) (path-slugs slug))
          (tru "This value can''t be empty, as it goes in the URL''s path.")))))

(defn- parameter-values
  "The values of the typed `parameters` of a definition whose request is `request-template`, by slug: those of
  `request-parameters`, the caller's values by slug, a nil one counting as none, with defaults filled in.

  Throws a 400 `not-configured` naming each hidden parameter whose fixed value is wrong: missing though required, or
  refused by the same checks as a caller's value. Otherwise throws a 400 `invalid-parameters` whose `:errors` say, by
  slug, what is wrong: a key no parameter has, a value for a hidden parameter, a missing required value, a value its
  parameter refuses, or an empty string, an empty list or `[\"\"]` for a parameter in the URL's path, which would make
  an empty path segment."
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
     :groups     (http-actions.db/user-group-names id)}))

(defn- send-and-map!
  "Send `rendered`, the request of a call of the HTTP `action`, with `identity` as its `X-Metabase-Identity` header when
  it isn't nil, and return the `result` of the response that `response-spec` maps it to. `trace`, a volatile or nil,
  gets the raw response. A response that says when to retry holds the action back until then; `opts` are
  [[execute!]]'s."
  [{:keys [action opts rendered identity secrets response-spec timeout-ms trace]}]
  (let [response (http-request/send! rendered (cond-> {:timeout-ms timeout-ms :secrets secrets}
                                                identity (assoc :identity-header identity)))]
    (when trace (vswap! trace assoc :response response))
    (try
      (:result (http-request/map-response response-spec response (map :value (vals secrets))))
      (catch ExceptionInfo e
        (some->> (:retry-after (ex-data e)) (hold-upstream! action opts))
        (throw e)))))

(defn- refresh?
  "Whether `opts`, [[execute!]]'s, skip the stored result and store a new one: `:fresh?`, which only a superuser's call
  may ask, so that no viewer spends the upstream's quota."
  [{:keys [fresh?]}]
  ;; never `api/*is-superuser?*`: the public endpoints run as an admin
  (boolean (and fresh? (:is_superuser @api/*current-user*))))

(defn- cache-scope
  "Who calls, as far as the cache key of a call needs it: the claims of `identity`, the token signed for the call, when
  it sends one, as the upstream may answer on any of them; the id of `user` when `names`, the request's placeholders,
  name the user; otherwise nil, as equal requests get equal answers whoever sends them."
  [identity names user]
  (cond
    identity            (http-cache/identity-claims identity)
    (seq (:user names)) (:id user)))

(defn- call!
  "Run the call of the HTTP `action` that `call` describes, and return `{:result}`, or with `ttl`, the seconds its
  definition keeps a result for, what [[http-cache/fetch!]] answers.

  Every call renders the request from `ctx`, signs the identity of `user` when the request says so, the app, action
  and request id the identity names being `identity-claims`, and checks each secret's origin, before the stored result
  may answer it. A call that the stored result doesn't answer is refused while the action is held back, then charged
  to the upstream budget; `opts` are [[execute!]]'s. `trace`, a volatile or nil, gets the rendered request, the values
  to mask, and then the raw response, as each comes."
  [{:keys [action opts definition ctx secrets user names identity-claims ttl trace]}]
  (let [{:keys [request response]} definition
        rendered  (http-request/render-request request ctx)
        _         (when trace (vswap! trace assoc :rendered rendered :mask-values (map :value (vals secrets))))
        identity  (when (:sign_identity request)
                    (http-request/sign-identity (merge identity-claims
                                                       {:user   user
                                                        :method (:method rendered)
                                                        :url    (:url rendered)})))
        _         (when (and trace identity)
                    (vswap! trace #(-> % (assoc :identity identity) (update :mask-values conj identity))))
        _         (http-request/check-secret-origins! rendered secrets)
        upstream! #(do (check-upstream-hold! action opts)
                       (charge-upstream-budget! opts))
        send!     #(send-and-map! {:action        action
                                   :opts          opts
                                   :rendered      rendered
                                   :identity      identity
                                   :secrets       secrets
                                   :response-spec response
                                   :timeout-ms    (:timeout_ms request default-timeout-ms)
                                   :trace         trace})]
    (if ttl
      (http-cache/fetch! (http-cache/cache-key (:id action) rendered response (cache-scope identity names user))
                         ttl
                         {:fresh?         (refresh? opts)
                          :invalidated-at (:cache_invalidated_at action)
                          :on-miss!       upstream!}
                         send!)
      (do (upstream!)
          {:result (send!)}))))

(def ^:private viewer-messages
  "What a user who isn't an admin reads in place of the message of an error with each code, which names what is set up
  or missing on the instance: a secret, an env value, a host or a template."
  {"not-configured"   (deferred-tru "This action isn''t set up on this instance.")
   "host-not-allowed" (deferred-tru "This action calls a host that this instance doesn''t allow.")})

(defn- client-error
  "`e`, an error with an `:error-code`, as the execute endpoints answer it: `{message, error-code, upstream-status?,
  errors?}`, the message of [[viewer-messages]] for a user who isn't an admin. Its `:retry-after`, which isn't in the
  body, is kept for the endpoint's `Retry-After` header."
  [^ExceptionInfo e]
  (let [{:keys [error-code] :as data} (ex-data e)
        message (if-let [generic (and (not api/*is-superuser?*) (viewer-messages error-code))]
                  (str generic)
                  (ex-message e))]
    ;; `e` is the cause for the server log; the API error handling sends no cause of a non-500 error
    (ex-info message
             (-> (select-keys data [:status-code :error-code :upstream-status :errors :retry-after])
                 (assoc :message message :response/keys #{:upstream-status}))
             e)))

(defn- check-cacheable
  "Throws a 400 `not-cacheable` for a read hook's call, `opts` with `:read?`, of an action whose `definition` keeps no
  result: an app built while it did reads it on every render, which an action that may now write mustn't serve."
  [definition {:keys [read?]}]
  (when (and read? (not (cache-ttl-seconds definition)))
    (throw (ex-info (tru "This action doesn''t cache its result, so it can''t run as a read.")
                    {:status-code 400 :error-code "not-cacheable"}))))

(defn- execute-traced!
  "[[execute!]], recording in `trace`, a volatile or nil, what [[call!]] records."
  [action request-parameters {:keys [http-grant data-app client-request-id] :as opts} trace]
  (check-enabled)
  (check-grant opts)
  (try
    (let [{:keys [definition env-defaults]} (resolve! action)
          {:keys [parameters request]}      definition
          _          (check-cacheable definition opts)
          values     (parameter-values parameters request request-parameters)
          user       (current-user)
          id         (request-id (:id user) (when (= :data-app http-grant) client-request-id))
          names      (http-request/template-names request)
          secrets    (http-request/secret-values (:secrets names))
          ;; the admin test shows the raw response, which no stored result keeps
          ttl        (when-not (= :admin-test http-grant) (cache-ttl-seconds definition))
          supplied   (select-keys values (keys request-parameters))
          called     (actions/with-audited-execution
                       {:action       :http-action/execute
                        :action-id    (:id action)
                        :dashboard-id (:dashboard-id opts)
                        :database-id  nil
                        :user-id      (:id user)
                        :context      (:context opts :action-execute)
                        :native?      false
                        :template     {:type :internal, :action :http-action/execute, :action-id (:id action)}
                        :inputs       (if (seq supplied) [supplied] [])}
                       (fn [{:keys [outcome]}]
                         {:cache_hit (= :hit outcome)})
                       (call! {:action          action
                               :opts            opts
                               :definition      definition
                               :ctx             {:params  values
                                                 :user    (update-keys user u/qualified-name)
                                                 :env     (merge env-defaults (http-request/env-values (:env names)))
                                                 :secrets (update-vals secrets :value)
                                                 :request {"id" id}
                                                 :app     {"slug" (:slug data-app) "entity_id" (:entity_id data-app)}
                                                 :action  {"entity_id" (:entity_id action)}
                                                 :config  {}}
                               :secrets         secrets
                               :user            user
                               :names           names
                               :identity-claims {:app (:slug data-app) :action (:entity_id action) :request-id id}
                               :ttl             ttl
                               :trace           trace}))]
      (if ttl
        (http-cache/marked-result called ttl)
        (:result called)))
    (catch ExceptionInfo e
      (throw (if (:error-code (ex-data e)) (client-error e) e)))))

(defn execute!
  "Run the HTTP `action` with `request-parameters`, the caller's values by parameter slug, and return the `result`
  fields its response declares, by name. `opts` are those of [[metabase.actions.execution/execute-action!]].

  The call runs only under the grant in `:http-grant` that the endpoint that checked it set: `:data-app`, with the app
  in `:data-app`, `:dev-preview` or `:admin-test`. Under `:data-app`, the `X-Metabase-Request-Id` header in
  `:client-request-id` makes the [[request-id]]; the others get a fresh one per call. Each call that gets past its
  parameters records one audit row, with `cache_hit` true when the stored result answered it.

  An action whose response declares a cache answers from the result a call with the same key stored, as
  [[http-cache/fetch!]] says, except under `:admin-test`; `:fresh?` skips it for a superuser. Its result then carries
  what [[http-cache/cache-headers]] answers in its metadata. `:read?`, a read hook's call, is refused for an action
  that doesn't cache.

  Throws a 402 without the data apps feature, and otherwise an `ex-info` with `{:status-code :error-code}` and
  `:upstream-status` or `:errors` where they apply: a 403 `not-allowed` without a grant, a 400 `invalid-parameters`, a
  400 `not-cacheable`, a 400 `not-configured` or `host-not-allowed`, whose message is generic for a user who isn't an
  admin, a 429 `too-many-requests` over the upstream budget or while the action is held back, or an upstream error of
  [[metabase-enterprise.http-request.core/send!]] or [[metabase-enterprise.http-request.core/map-response]]."
  [action request-parameters opts]
  (execute-traced! action request-parameters opts nil))

(defn- utf-8-string ^String [^bytes body-bytes]
  (String. body-bytes StandardCharsets/UTF_8))

(defn- traced-run
  "What a test run shows of `trace`, as [[call!]] recorded it, and of `outcome`, its result or error: the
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

(mu/defn test-http-action! :- ::http-actions.schema/http-action.test-run
  "Run the HTTP `action`, saved or a draft without an `:id`, with `request-parameters`, and show what happened on the
  wire: the request as sent, the raw response when one arrived, and the `result` fields, or the `error`, `{message,
  error-code, failure-condition?}`, when the request failed once rendered, `failure-condition` being the `{index path}`
  of the response's `failure_when` condition that a success status matched. Every value of a secret it uses, and the
  identity it sends, is masked.

  It backs the test of an action in its editor, which needs the upstream's real status, headers and body to write the
  response paths. [[execute!]], and [[metabase.actions.execution/execute-action!]] above it, return only the result,
  as app code calls them, so this runs the same steps, with the same grant check, and keeps what they saw.

  Only a caller that has checked that the current user is a superuser passes `opts` with `{:http-grant :admin-test}`;
  without that grant, or without a current user, it throws a 403 `not-allowed`. A draft is checked next, as
  [[validate!]] checks a write, but for its name. Throws what [[execute!]] throws when the request can't be rendered,
  and a 400 on a workspace instance, which runs no action."
  [action             :- [:or ::actions.schema/action ::http-actions.schema/http-action.draft]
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
                      ;; the condition is only on the cause, as [[client-error]] keeps only what an app gets
                      {:error (merge (select-keys (ex-data e) [:message :error-code])
                                     (select-keys (ex-data (ex-cause e)) [:failure-condition]))}
                      (throw e))))]
    (traced-run @trace outcome)))

(defn action-parameters
  "The parameters of the HTTP `action`, computed as [[computed-parameters]] does from the definition it resolves to;
  none for a template action that doesn't resolve."
  [action]
  (computed-parameters (:definition (resolution action))))

;;; --------------------------------------------------- Status -----------------------------------------------------

(defn- resolution-status
  "The status of an HTTP action whose [[resolution]] is `resolved`, as [[status]] says, `set-names` being those of the
  names it uses that are set, as [[http-request/set-names]] answers, and `identity-errors` a delay of
  [[http-request/identity-setup-errors]]."
  [{:keys [definition env-defaults errors invalid-definition missing-definition] :as resolved} set-names identity-errors]
  (cond
    missing-definition
    {:status :broken :reasons [missing-definition]}

    invalid-definition
    {:status :broken :reasons [(invalid-definition-message invalid-definition)]}

    (contains? resolved :unknown-template)
    {:status :broken :reasons [(unknown-template-message (:unknown-template resolved))]}

    errors
    {:status :broken :reasons [(unresolved-message errors)]}

    :else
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
  (let [resolved  (mapv resolution actions)
        used      (fn [k] (into #{} (mapcat (comp k :definition)) resolved))
        set-names (http-request/set-names {:secrets (used :secrets) :env (used :env)})
        identity  (delay (http-request/identity-setup-errors))]
    (mapv #(resolution-status % set-names identity) resolved)))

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
  "`actions` with the [[status]] of each HTTP action among them as its `:status`, read as [[statuses]] reads them."
  [actions]
  (let [http-actions (filter actions/http-type? actions)
        id->status   (zipmap (map :id http-actions) (statuses http-actions))]
    (mapv #(cond-> % (actions/http-type? %) (assoc :status (id->status (:id %)))) actions)))

;;; --------------------------------------------------- Usages -----------------------------------------------------

(defn- used-names
  "The names of the secrets and env values the HTTP action `action` uses, as `{:secrets names :env names}`, with
  `:env-defaults`, the default each env value falls back to while it isn't set, by name: the names the definition it
  resolves to declares and the defaults of its template's env slots, or for a template action that doesn't resolve, the
  names it binds slots to and no defaults."
  [{:keys [http_action_provider] :as action}]
  (let [{:keys [definition env-defaults]} (resolution action)]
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
