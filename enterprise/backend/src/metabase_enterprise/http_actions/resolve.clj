(ns metabase-enterprise.http-actions.resolve
  "What an HTTP action is: the check every write of one runs, its definition, and the secrets and env values it uses."
  (:require
   [metabase-enterprise.http-actions.definition :as definition]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.actions.core :as actions :refer [errors-summary]]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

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
          message      (tru "The template {0} is unknown." template-ref)]
      (throw (not-configured message {:http_action_provider.template message} {:unknown-template true})))))

(defn resolve-action
  "What the HTTP `action` resolves to, `{:definition}`: for an `http_action` its own definition. Throws a 400
  `not-configured` for an action whose row holds no definition, which only a write past the write functions leaves; for
  an `http_action` whose definition [[validate!]] would refuse, which an import without the data apps feature stores
  unchecked; and for a template action, whose definition its schema refuses or whose template is unknown. The data of
  the error holds the errors by the key of their path as `:definition-errors`, and `:unknown-template` for an unknown
  template."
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
        {:definition definition})

      :else
      (resolve-template-action definition))))

(defn resolve-definition
  "The effective `http_action` definition of the HTTP `action`, which running it, testing it and a data app's schema
  read: an `http_action`'s own. Throws what [[resolve-action]] throws."
  [action]
  (:definition (resolve-action action)))

;;; ------------------------------------------------- Validation ---------------------------------------------------

(defn- action-errors
  "The errors of the HTTP action `action`, by the key of their path. An unknown template isn't one."
  [action]
  (merge
   (definition/errors (definition/column-problems action))
   (try
     (resolve-action action)
     nil
     (catch ExceptionInfo e
       (let [{:keys [definition-errors unknown-template]} (ex-data e)]
         (cond
           (nil? definition-errors) (throw e)
           unknown-template         nil
           :else                    definition-errors))))))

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

  The name being unique, and a template action's template existing and its parameters only narrowing the template's,
  need other rows or the templates, so it doesn't check them."
  [action]
  (when-let [errors (not-empty (action-errors action))]
    (throw (invalid-action (tru "The HTTP action {0} is invalid: {1}" (pr-str (:name action)) (errors-summary errors))
                           errors))))

(defn check-draft
  "Throws what [[validate!]] throws for `draft`, an HTTP action that isn't saved, but for its name, which a draft
  needn't have."
  [draft]
  (when-let [errors (not-empty (dissoc (action-errors draft) :name))]
    (throw (invalid-action (tru "The HTTP action is invalid: {0}" (errors-summary errors)) errors))))

;;; --------------------------------------------------- Usages -----------------------------------------------------

(defn- used-names
  "The names of the secrets and env values the HTTP action `action` uses, `{:secrets names :env names}`: those an
  `http_action` declares, or for a template action, the names it binds slots to."
  [{:keys [http_action http_action_provider] :as action}]
  (if (= :http_action (definition/definition-key action))
    (select-keys http_action [:secrets :env])
    {:secrets (vals (:secrets http_action_provider))
     :env     (vals (:env http_action_provider))}))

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
          (actions/unarchived-http-actions)))
