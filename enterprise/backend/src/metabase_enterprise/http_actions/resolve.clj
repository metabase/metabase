(ns metabase-enterprise.http-actions.resolve
  "What an HTTP action is: the check every write of one runs, its definition, and the secrets and env values it uses."
  (:require
   [malli.core :as mc]
   [malli.transform :as mtx]
   [metabase-enterprise.http-actions.definition :as definition]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.actions.core :as actions :refer [errors-summary]]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn- not-configured
  "A 400 `not-configured` with `message`, whose `:definition-errors` are `errors`, the refusal [[validate!]] answers
  with."
  [message errors & {:as more}]
  (http-request/error 400 "not-configured" message (assoc more :definition-errors errors)))

(defn- unresolved [errors]
  (not-configured (tru "The template action doesn''t resolve to a valid definition: {0}" (errors-summary errors)) errors))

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
      (throw (not-configured message {:http_action_provider.template message} :unknown-template true)))))

(defn resolve-action
  "What the HTTP `action` resolves to, `{:definition}`. Throws a 400 `not-configured`, its `:definition-errors` by path,
  for an action without a valid definition, which an import without the data apps feature can store, and for a
  template action, whose template is unknown (`:unknown-template`) or bound wrong."
  [action]
  (let [k          (definition/definition-key action)
        definition (get action k)]
    (cond
      (nil? definition)
      (let [message (tru "An action of type {0} needs its {1}." (u/qualified-name (:type action)) (name k))]
        (throw (not-configured message {k message})))

      (= :http_action k)
      (let [errors (definition/errors (definition/own-problems [k] definition))]
        (when (seq errors)
          (throw (not-configured (tru "The definition of this HTTP action is invalid: {0}" (errors-summary errors))
                                 errors)))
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

(defenterprise validate!
  "Throws a 400 whose `:errors` map the path of each wrong part of `action`, an HTTP action about to be written, to what
  is wrong, as [[metabase-enterprise.http-actions.definition]] checks it. What needs other rows, a unique name or a
  template that exists, isn't checked here."
  :feature :data-apps
  [action _import?]
  (when-let [errors (not-empty (action-errors action))]
    (throw (invalid-action (tru "The HTTP action {0} is invalid: {1}" (pr-str (:name action)) (errors-summary errors))
                           errors))))

(defn check-draft
  "Throws what [[validate!]] throws for `draft`, an HTTP action that isn't saved, but for its name, which a draft
  needn't have."
  [draft]
  (when-let [errors (not-empty (dissoc (action-errors draft) :name))]
    (throw (invalid-action (tru "The HTTP action is invalid: {0}" (errors-summary errors)) errors))))

(def ^:private undeclared-keys-remover
  ;; only the maps that refuse a key they don't declare; Malli's strip-extra-keys transformer would also drop the
  ;; entries of a `:map-of`, such as headers, whose value is wrong, which the check must still refuse
  (mtx/transformer
   {:decoders {:map {:compile (fn [schema _]
                                (when (:closed (mc/properties schema))
                                  (let [ks (set (mc/explicit-keys schema))]
                                    {:enter #(cond-> % (map? %) (select-keys ks))})))}}}))

(defenterprise without-unknown-keys
  "`definition`, the value of the column `k` of an HTTP action, without the keys its schema doesn't declare, which an
  import drops as it drops the keys any entity's spec doesn't read."
  ;; whatever the token: an import stores an HTTP action without the feature too
  :feature :none
  [k definition]
  (mc/decode ({:http_action          ::http-actions.schema/http-action
               :http_action_provider ::http-actions.schema/http-action-provider} k)
             definition
             undeclared-keys-remover))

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
