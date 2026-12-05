(ns metabase-enterprise.http-actions.definition
  "The problems of the definitions of HTTP actions: of an `http_action`, of a template action against its template, of
  the columns around them and of the providers of templates. Every check answers a sequence of `[path message]`, and
  [[errors]] folds one into the `:errors` of a refusal."
  (:require
   [clojure.string :as str]
   [malli.error :as me]
   [metabase-enterprise.http-actions.parameter :as parameter]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(defn- path-key
  "The key in the `:errors` of a refusal of `path`, keys and indexes into an Action: `:http_action.parameters[0].slug`."
  [path]
  (keyword (reduce (fn [s k]
                     (if (integer? k)
                       (str s "[" k "]")
                       (str s (when (seq s) ".") (u/qualified-name k))))
                   ""
                   path)))

(defn- sentence
  "`message` capitalized and ending in a period, as Malli's messages don't."
  [message]
  (cond-> (u/capitalize-first-char message)
    (not (str/ends-with? message ".")) (str ".")))

(defn errors
  "The `:errors` of a refusal for `problems`, `[path message]`, by the key of each path. Messages of one key are joined
  as sentences, with a space, as when a value fails each schema of an `:or`."
  [problems]
  (reduce (fn [m [path message]]
            (update m (path-key path) #(if % (str (sentence %) " " (sentence message)) message)))
          {}
          problems))

(defn schema-problems
  "The problems of `value` against `schema`, `path` leading to `value`."
  [schema value path]
  (for [error (:errors (mr/explain schema value))]
    [(into path (:in error)) (me/error-message error)]))

(defn stringify-keys
  "`m` with its keys, keywords as JSON decodes them, as strings."
  [m]
  (update-keys m u/qualified-name))

(defn definition-key
  "The column that holds the definition of the HTTP `action`."
  [action]
  (if (= :http_action (keyword (:type action))) :http_action :http_action_provider))

;;; ------------------------------------------------ http_action ---------------------------------------------------

(defn- undeclared-problems
  "The problem at `path` of the placeholders of namespace `ns-name` that `used` names and `declared` doesn't, nil when
  there are none; `declared` is the list named `list-name`."
  [path ns-name used declared list-name]
  (when-let [undeclared (seq (sort (remove (set declared) used)))]
    [[path (tru "These placeholders aren''t declared in {0}: {1}."
                list-name
                (str/join ", " (map #(str "{{" ns-name "." % "}}") undeclared)))]]))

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

(defn- http-action-problems
  "The problems of `definition`, an `http_action` definition that its schema accepts, `path` leading to `definition`.
  `config` holds the slugs of the config entries of a template checked as an `http_action`, which its `{{config.*}}`
  placeholders must name; nil for an `http_action`, which has none."
  [path {:keys [parameters secrets env request response]} config]
  (let [at            #(into path %&)
        ;; nil when a template doesn't parse, which `request-template-errors` reports
        names         (http-request/template-names request)
        slugs         (map :slug parameters)
        both-in-query (seq (filter (url-query-names (:url request)) (map u/qualified-name (keys (:query request)))))]
    (concat
     (for [[error-path message] (http-request/request-template-errors request)]
       [(into (at :request) error-path) message])
     (when-let [twice (repeated slugs)]
       [[(at :parameters) (tru "Each parameter needs its own slug: {0}." twice)]])
     (mapcat (fn [i p] (parameter/parameter-problems (at :parameters i) p)) (range) parameters)
     (undeclared-problems (at :parameters) "params" (:params names) slugs "parameters")
     (undeclared-problems (at :secrets) "secrets" (:secrets names) secrets "secrets")
     (undeclared-problems (at :env) "env" (:env names) env "env")
     (when-let [twice (repeated config)]
       [[(at :config) (tru "Each config entry needs its own slug: {0}." twice)]])
     (if config
       (undeclared-problems (at :config) "config" (:config names) config "config")
       (when (seq (:config names))
         [[(at :request) (tru "Only a template uses {0} placeholders." "{{config.*}}")]]))
     (when both-in-query
       [[(at :request :query) (tru "The URL''s query string already has {0}." (str/join ", " (sort both-in-query)))]])
     (when-let [message (and (:cache response) (http-request/write-reason request names))]
       [[(at :response :cache) message]]))))

(defn own-problems
  "The problems of `definition` as the definition of an `http_action`, `path` leading to it."
  [path definition]
  (or (seq (schema-problems ::http-actions.schema/http-action definition path))
      (http-action-problems path definition nil)))

(defn column-problems
  "The problems of the HTTP `action`'s name and of the columns that it has but leaves empty, and of the definition of
  the other type that it has."
  [action]
  (let [computed  (tru "An HTTP action computes its parameters from its definition.")
        own-key   (definition-key action)
        other-key (if (= :http_action own-key) :http_action_provider :http_action)]
    (concat
     (schema-problems ::http-actions.schema/http-action.identifier (:name action) [:name])
     (for [[k message] {:model_id               (tru "An HTTP action has no model.")
                        :public_uuid            (tru "An HTTP action can''t be made public.")
                        :parameters             computed
                        :parameter_mappings     computed
                        :visualization_settings computed}
           :when       (some? (get action k))]
       [[k] message])
     (when (some? (get action other-key))
       [[[other-key] (tru "An action of type {0} has no {1}." (u/qualified-name (:type action)) (name other-key))]]))))

;;; ------------------------------------------------- Templates ----------------------------------------------------

(defn- override-problems
  "The problems of `overrides`, how a template action narrows the template's typed `parameters`, by slug: an override
  of no parameter, one that doesn't only narrow, and a narrowed parameter that its schema or its own limits refuse."
  [parameters overrides]
  (let [slug->parameter (u/index-by :slug parameters)]
    (mapcat (fn [[slug override]]
              (let [path [:http_action_provider :parameters slug]]
                (if-let [template-parameter (slug->parameter slug)]
                  (if-let [messages (seq (parameter/loosening-messages template-parameter override))]
                    [[path (str/join " " messages)]]
                    (let [merged (parameter/narrow template-parameter override)]
                      (or (seq (schema-problems ::http-actions.schema/http-action.parameter merged path))
                          (parameter/parameter-problems path merged))))
                  [[path (tru "The template has no parameter {0}." slug)]])))
            overrides)))

(defn- config-value-message
  "What is wrong with `value`, nil meaning none, as the value of the template's config `entry`, or nil: missing though
  required, holding more than text and `{{env.*}}` placeholders, holding placeholders in an entry that isn't a string,
  or refused as a value of the entry's type. A string without placeholders is checked as the text it stands for, its
  escapes read."
  [{:keys [required] entry-type :type :as entry} value]
  (cond
    (nil? value)
    (when required
      (tru "This config entry needs a value."))

    (not (string? value))
    (parameter/value-error entry value)

    :else
    (let [{:keys [error text]} (http-request/config-value-check value)]
      (cond
        error
        error

        (some? text)
        (parameter/value-error entry text)

        (not= "string" (u/qualified-name entry-type))
        (tru "Only a string config entry can hold {0} placeholders." "{{env.*}}")))))

(defn- config-problems
  "The problems of `config`, a template action's config values by slug, against `entries`, the template's config: a
  value of no entry, and what [[config-value-message]] finds in the value of each entry or its default."
  [entries config]
  (let [slugs (into #{} (map :slug) entries)]
    (concat
     (for [slug  (keys config)
           :when (not (contains? slugs slug))]
       [[:http_action_provider :config slug] (tru "The template has no config entry {0}." slug)])
     (for [{:keys [slug] :as entry} entries
           :let [message (config-value-message entry (get config slug (:default entry)))]
           :when message]
       [[:http_action_provider :config slug] message]))))

(defn- binding-problems
  "The problems of `bindings`, slot names to the names they read instead, at `k` of a template action, naming a slot
  that none of `slots`, the provider's, has, with `message`, a function of the slot name."
  [k slots bindings message]
  (let [slot-names (into #{} (map :slot) slots)]
    (for [slot  (keys bindings)
          :when (not (contains? slot-names slot))]
      [[:http_action_provider k slot] (message slot)])))

(defn- cache-problems
  "The problem of `cache`, how a template action narrows the cache of its template, whose own is `template-cache`: a
  TTL on a template that keeps no result, or one above the template's. Whether a call only reads is the template's to
  say."
  [template-cache cache]
  (when-let [message (when (map? cache)
                       (cond
                         (nil? template-cache)
                         (tru "The template doesn''t cache its result, so an action that uses it can''t.")

                         (> (:ttl_seconds cache) (:ttl_seconds template-cache))
                         (tru "ttl_seconds can only lower the template''s {0}." (str (:ttl_seconds template-cache)))))]
    [[[:http_action_provider :cache] message]]))

(defn template-problems
  "The problems of `definition`, a template action's, against `provider` and its `template`: how it narrows the
  template's parameters, its config values, its slot bindings and its cache."
  [{:keys [parameters config secrets env cache]} provider template]
  (concat
   (override-problems (:parameters template) (stringify-keys parameters))
   (config-problems (:config template) (stringify-keys config))
   (binding-problems :secrets (:secrets provider) (stringify-keys secrets)
                     #(tru "The provider has no secret slot {0}." %))
   (binding-problems :env (:env provider) (stringify-keys env)
                     #(tru "The provider has no variable slot {0}." %))
   (cache-problems (get-in template [:response :cache]) cache)))

(defn provider-errors
  "The errors of `provider`, a provider of templates, by the key of their path, or nil: what its schema refuses, a slot
  name or template id it repeats, and in each template what [[http-action-problems]] finds in an `http_action` with the
  template's parameters and request that declares the provider's slots, `{{config.*}}` placeholders naming the
  template's config entries instead of being refused. An undeclared `{{secrets.*}}` or `{{env.*}}` placeholder is keyed
  by the template, as `templates[0].secrets`."
  [{:keys [secrets env templates] :as provider}]
  (or (not-empty (errors (schema-problems ::http-actions.schema/provider provider [])))
      (let [secret-slots (map :slot secrets)
            env-slots    (map :slot env)]
        (not-empty
         (errors
          (concat
           (when-let [twice (repeated secret-slots)]
             [[[:secrets] (tru "Each secret slot needs its own name: {0}." twice)]])
           (when-let [twice (repeated env-slots)]
             [[[:env] (tru "Each variable slot needs its own name: {0}." twice)]])
           (when-let [twice (repeated (map :id templates))]
             [[[:templates] (tru "Each template needs its own id: {0}." twice)]])
           (mapcat (fn [i {:keys [parameters request response config]}]
                     (http-action-problems [:templates i]
                                           {:parameters parameters
                                            :secrets    secret-slots
                                            :env        env-slots
                                            :request    request
                                            :response   response}
                                           (mapv :slug config)))
                   (range)
                   templates)))))))
