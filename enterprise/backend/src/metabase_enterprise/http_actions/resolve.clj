(ns metabase-enterprise.http-actions.resolve
  "What an HTTP action is: the check every write of one runs, the definition a template action resolves to, whether it
  can run here, and the secrets and env values it uses."
  (:require
   [clojure.string :as str]
   [malli.core :as mc]
   [malli.transform :as mtx]
   [metabase-enterprise.http-actions.definition :as definition]
   [metabase-enterprise.http-actions.parameter :as parameter]
   [metabase-enterprise.http-actions.providers :as providers]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.actions.core :as actions :refer [errors-summary]]
   [metabase.actions.schema :as actions.schema]
   [metabase.premium-features.core :refer [defenterprise]]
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
  (let [bindings (update-keys bindings u/qualified-name)]
    (into {} (map (fn [{:keys [slot]}] [slot (get bindings slot slot)])) slots)))

(defn- resolve-template
  "The template action `definition` with `provider` and its `template` as `{:definition :env-defaults}`: an
  `http_action` definition (the config filled in, the slots renamed, the parameters narrowed, the cache lowered or
  off), and the default of each env slot its request reads, by the name it reads."
  [definition {secret-slots :secrets env-slots :env} template]
  (let [overrides (update-keys (:parameters definition) u/qualified-name)
        config    (merge (into {}
                               (keep (fn [{:keys [slug default]}] (when (some? default) [slug default])))
                               (:config template))
                         (update-keys (:config definition) u/qualified-name))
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
          template     (providers/template template-ref)
          provider     (providers/provider (first (str/split template-ref #"/")))]
      (when-not template
        (let [message (tru "The template {0} is unknown." template-ref)]
          (throw (not-configured message {:http_action_provider.template message} :unknown-template true))))
      (check-resolves! (definition/template-problems definition provider template))
      (let [resolved (try
                       (resolve-template definition provider template)
                       (catch ExceptionInfo e
                         (throw (unresolved {:http_action_provider.config (ex-message e)}))))]
        (check-resolves! (definition/own-problems path (:definition resolved)))
        (update resolved :definition with-response-defaults)))))

(defn resolve-action
  "What the HTTP `action` resolves to, `{:definition :env-defaults}`: an `http_action`'s own definition, or what
  [[resolve-template]] makes of a template action's, with the response defaults of its body. Throws a 400
  `not-configured`, its `:definition-errors` by path, for an action without a valid definition, which an import
  without the data apps feature can store, and for a template action whose template is unknown (`:unknown-template`)
  or doesn't resolve."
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

(defenterprise validate!
  "Throws a 400 whose `:errors` map the path of each wrong part of `action`, an HTTP action about to be written, to what
  is wrong, as [[metabase-enterprise.http-actions.definition]] checks it. An unknown template is refused unless
  `import?`, as the file may come from a newer Metabase. A unique name needs other rows and isn't checked here."
  :feature :data-apps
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
  "What `draft`, an unsaved HTTP action or a saved one's map, resolves to: `{:http_action definition :env_defaults
  {env-name default}}`, for the editor's resolved view and detaching. Throws what [[check-draft]] throws."
  [draft]
  (check-draft draft)
  (let [{:keys [definition env-defaults]} (resolve-action draft)]
    {:http_action definition :env_defaults env-defaults}))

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

(defenterprise action-parameters
  "The parameters of the HTTP `action`, computed from the definition it resolves to; none when it doesn't resolve."
  :feature :data-apps
  [action]
  (parameter/computed-parameters (:definition (try-resolve action))))

;;; --------------------------------------------------- Status -----------------------------------------------------

(defn- resolved-status
  "The status of an HTTP action that [[try-resolve]] answered `resolved`, given the `set-names` and a delay of the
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
  "Whether each of the HTTP `actions` can run on this instance, `{:status :reasons}`, in order: `:broken` when it
  doesn't resolve, `:needs-setup` when a secret or env value it names isn't set (an env slot with a default is) or
  its identity can't be signed, else `:ok`. One read of the set names for all of them."
  [actions :- [:sequential :map]]
  (let [resolved  (mapv try-resolve actions)
        used      (fn [k] (into #{} (mapcat (comp k :definition)) resolved))
        set-names (http-request/set-names {:secrets (used :secrets) :env (used :env)})
        identity  (delay (http-request/identity-setup-errors))]
    (mapv #(resolved-status % set-names identity) resolved)))

(defenterprise with-statuses
  "`actions` with the [[statuses]] of the HTTP actions among them as their `:status`."
  :feature :data-apps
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
