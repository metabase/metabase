(ns metabase-enterprise.http-actions.resolve
  "What an HTTP action is: its definition merged with its service's, the check every write of one runs, and the
  secrets and variables it uses."
  (:require
   [metabase-enterprise.http-actions.definition :as definition]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.actions.core :as actions :refer [errors-summary]]
   [metabase.actions.schema :as actions.schema]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn- with-response-defaults
  "`definition`, an effective `http_action` definition, with the response [[http-request/effective-response]] gives it:
  the defaults of a `graphql` body for what neither the action nor its service sets."
  [{:keys [request response] :as definition}]
  (if-let [response (http-request/effective-response request response)]
    (assoc definition :response response)
    definition))

(defn- not-configured
  "A 400 `not-configured` with `message`, whose `:definition-errors` are `errors`, by the key of their path."
  [message errors & {:as more}]
  (http-request/error 400 "not-configured" message (assoc more :definition-errors errors)))

(defn- merge-headers
  "The `service` headers with the `action` headers added, an action header replacing each service header whose name
  equals its own, ignoring case."
  [service action]
  (let [replaced (into #{} (map (comp u/lower-case-en u/qualified-name)) (keys action))]
    (not-empty (merge (into {} (remove (comp replaced u/lower-case-en u/qualified-name key)) service) action))))

(defn- merge-cache
  "The cache of an action whose own `cache` narrows its service's `service-cache`: none when either keeps none, else the
  smaller TTL, so a service lowered later lowers its actions too."
  [service-cache cache]
  (cond
    (or (nil? service-cache) (false? cache)) nil
    (nil? cache)                             service-cache
    :else                                    {:ttl_seconds (min (:ttl_seconds service-cache) (:ttl_seconds cache))}))

(defn- merge-response
  "The response an action reads: each of its keys over `service-response`'s, but `:cache`, which [[merge-cache]] merges."
  [service-response response]
  (let [cache (merge-cache (:cache service-response) (:cache response))]
    (cond-> (merge (dissoc service-response :cache) (dissoc response :cache))
      cache (assoc :cache cache))))

(mu/defn merge-definition :- ::http-actions.schema/effective-definition
  "What the HTTP action with the stored definition `definition` runs, given `service`, the definition columns of its
  service: the service's URL followed by the action's path, the service's headers with the action's added and
  replacing those of the same name, ignoring case, the action's timeout and response keys over the service's, the
  service's identity, the cache the service keeps, lowered or turned off by the action's, and the names of the secrets
  and variables the request then uses."
  [{service-request :request service-response :response} :- [:map [:request :map]]
   {:keys [service parameters request response]}         :- [:map [:service :string]]]
  (let [headers         (merge-headers (:headers service-request) (:headers request))
        ;; only the service decides; a stored definition isn't checked again here, so any it holds is dropped
        merged-request  (cond-> (merge (select-keys service-request [:timeout_ms :sign_identity])
                                       (dissoc request :path :headers :sign_identity))
                          true    (assoc :url (str (:url service-request) (:path request)))
                          headers (assoc :headers headers))
        names           (http-request/template-names merged-request)
        merged-response (not-empty (merge-response service-response response))]
    (cond-> {:service   service
             :secrets   (vec (sort (:secrets names)))
             :variables (vec (sort (:variables names)))
             :request   merged-request}
      parameters      (assoc :parameters parameters)
      merged-response (assoc :response merged-response))))

(defn- services-of
  "The services the HTTP `actions` name, of the worktree this thread works in, by entity id, read in one statement."
  [actions]
  (http-request/services-by-entity-id
   (into #{} (comp (map #(get-in % [:http_action :service])) (filter #(mr/validate ms/NanoIdString %))) actions)))

(defn- variable-defaults
  "The default of each variable of `service` that lists one, by name."
  [service]
  (into {} (keep (fn [{variable-name :name default :default}] (when default [variable-name default]))) (:variables service)))

(defn- resolved
  "What the HTTP `action` resolves to given `services`, the services by entity id, as [[resolve-action]] answers."
  [action services]
  (let [definition (:http_action action)
        path       [:http_action]
        invalid    #(not-configured (tru "The definition of this HTTP action is invalid: {0}" (errors-summary %)) %)]
    (when (nil? definition)
      (let [message (tru "An HTTP action needs its http_action.")]
        (throw (not-configured message {:http_action message}))))
    (when-let [errors (not-empty (definition/errors (definition/own-problems path definition)))]
      (throw (invalid errors)))
    (let [service (or (services (:service definition))
                      (let [message (tru "The service of this HTTP action is missing.")]
                        (throw (not-configured message {:http_action.service message} :missing-service true))))
          merged  (merge-definition service definition)]
      (when-let [errors (not-empty (definition/errors (definition/effective-problems path merged)))]
        (throw (invalid errors)))
      {:definition (with-response-defaults merged) :variable-defaults (variable-defaults service)})))

(defn resolve-action
  "What the HTTP `action` resolves to, `{:definition :variable-defaults}`: its definition merged with its service's, and the
  default of each variable its service lists one for. Throws a 400 `not-configured`, its `:definition-errors` by
  path, for an action without a valid definition, which an import without the data apps feature can store, and for an
  action whose service is missing (`:missing-service`)."
  [action]
  (resolved action (services-of [action])))

;;; ------------------------------------------------- Validation ---------------------------------------------------

(defn- cache-narrowing-errors
  "The error of the HTTP `action`'s own cache TTL against its service's, by the key of its path: a TTL for a service that
  keeps no result, or one above the service's. Checked when the action is written only: a service lowered later lowers
  the action's cache instead, as [[merge-cache]] says."
  [action services]
  (let [{:keys [service response]} (:http_action action)
        ttl-seconds                 (get-in response [:cache :ttl_seconds])
        service-ttl                 (get-in (services service) [:response :cache :ttl_seconds])]
    (when-let [message (cond
                         ;; the schema refuses a TTL that isn't a whole number
                         (or (not (int? ttl-seconds)) (nil? (services service))) nil
                         (nil? service-ttl)
                         (tru "The service doesn''t cache its result, so its actions can''t.")
                         (> ttl-seconds service-ttl)
                         (tru "ttl_seconds can only lower the service''s {0}." (str service-ttl)))]
      {:http_action.response.cache message})))

(defn- action-errors
  "The errors of the HTTP action `action`, by the key of their path, given `services`, the services by entity id. A
  missing service isn't one for an import, which stores the action broken until its service comes."
  [action services import?]
  (merge
   (definition/errors (definition/column-problems action))
   (cache-narrowing-errors action services)
   (try
     (resolved action services)
     nil
     (catch ExceptionInfo e
       (let [{:keys [definition-errors missing-service]} (ex-data e)]
         (cond
           (nil? definition-errors)      (throw e)
           (and missing-service import?) nil
           :else                         definition-errors))))))

(defn- invalid-action
  "A 400 with `errors`, the messages by the key of their path, and `message`."
  [message errors]
  (ex-info message {:status-code 400 :errors errors}))

(defn refusals
  "For each of the HTTP `actions`, about to be written, in order, a 400 whose `:errors` map the path of each wrong part
  of it, as [[metabase-enterprise.http-actions.definition]] checks it once merged with its service, or nil when it has
  none. Reads their services in one statement."
  [actions import?]
  (let [services (services-of actions)]
    (mapv (fn [action]
            (when-let [errors (not-empty (action-errors action services import?))]
              (invalid-action (tru "The HTTP action {0} is invalid: {1}" (pr-str (:name action)) (errors-summary errors))
                              errors)))
          actions)))

(defenterprise validate!
  "Throws the first of the [[refusals]] of the HTTP `actions`, about to be written."
  :feature :data-apps
  [actions import?]
  (when-let [refusal (some identity (refusals actions import?))]
    (throw refusal)))

(defn check-draft
  "Throws what [[validate!]] throws for `draft`, an HTTP action that isn't saved, but for its name, which a draft
  needn't have."
  [draft]
  (when-let [errors (not-empty (dissoc (action-errors draft (services-of [draft]) false) :name))]
    (throw (invalid-action (tru "The HTTP action is invalid: {0}" (errors-summary errors)) errors))))

(defenterprise without-unknown-keys
  "`definition`, the `http_action` of an HTTP action, without the keys its schema doesn't declare, which an import drops
  as it drops the keys any entity's spec doesn't read."
  ;; whatever the token: an import stores an HTTP action without the feature too
  :feature :none
  [definition]
  (http-request/without-undeclared-keys ::http-actions.schema/http-action definition))

(defenterprise export-dependencies
  "The `[model id]` of the service of this worktree that each of the Actions `actions` names, a set for each, empty for
  a built-in service, which every instance has."
  ;; whatever the token: an export holds the HTTP actions an import stored without the feature too
  :feature :none
  [actions]
  (let [services (services-of actions)]
    (mapv #(let [{:keys [id builtin]} (get services (get-in % [:http_action :service]))]
             (if (and id (nil? builtin))
               #{[:model/HttpService id]}
               #{}))
          actions)))

(defenterprise import-dependencies
  "The `[model ref]` of the service that each of the Action `entities` names, a set for each, so that an import loads
  the service first and checks the action on it."
  :feature :none
  [entities]
  (mapv #(let [service (get-in % [:http_action :service])]
           (if (string? service) #{[:model/HttpService service]} #{}))
        entities))

;;; --------------------------------------------------- Status -----------------------------------------------------

(defn- service-names
  "The names each of the effective `definitions` uses, by its service: `{service-eid {:secrets names :variables names}}`, as
  [[http-request/ids-by-name]] takes them."
  [definitions]
  (reduce (fn [m {:keys [service secrets variables]}]
            (update m service (partial merge-with into) {:secrets secrets :variables variables}))
          {}
          definitions))

(defn- try-resolve
  "[[resolved]] of `action` given `services`, or `{:broken message}` when it refuses the action's definition or its
  service is missing. Any other error propagates."
  [action services]
  (try
    (resolved action services)
    (catch ExceptionInfo e
      (if (:definition-errors (ex-data e))
        {:broken (ex-message e)}
        (throw e)))))

(defn- resolved-status
  "The status of an HTTP action that [[try-resolve]] answered `resolved`, given `ids`, what
  [[http-request/ids-by-name]] answers for the names that are set, and a delay of the `identity-errors`."
  [{:keys [definition variable-defaults broken]} ids identity-errors]
  (if broken
    {:status :broken :reasons [broken]}
    (let [{:keys [service]} definition
          reasons           (http-request/setup-reasons
                             {:unset-secrets   (remove #(get-in ids [:secrets [service %]]) (:secrets definition))
                              :unset-variables (remove #(or (contains? variable-defaults %)
                                                            (get-in ids [:variables [service %]]))
                                                       (:variables definition))
                              :identity-errors (if (get-in definition [:request :sign_identity]) @identity-errors [])})]
      {:status (if (seq reasons) :needs-setup :ok) :reasons reasons})))

(mu/defn statuses :- [:sequential ::actions.schema/http-action.status]
  "Whether each of the HTTP `actions` can run on this instance, `{:status :reasons}`, in order: `:broken` when its
  service is missing or its definition doesn't pass the checks, `:needs-setup` when a secret or variable it uses has
  no value on its service (a variable with a default has one) or its identity can't be signed, else `:ok`. Reads the
  services and the set names of all of them at once."
  [actions :- [:sequential :map]]
  (let [services (services-of actions)
        results  (mapv #(try-resolve % services) actions)
        ids      (http-request/ids-by-name (service-names (keep :definition results)))
        identity (delay (http-request/identity-setup-errors))]
    (mapv #(resolved-status % ids identity) results)))

(defenterprise with-statuses
  "`actions` with the [[statuses]] of the HTTP actions among them as their `:status`."
  :feature :data-apps
  [actions]
  (let [http-actions (filterv actions/http-type? actions)
        id->status   (zipmap (map :id http-actions) (statuses http-actions))]
    (mapv #(cond-> % (actions/http-type? %) (assoc :status (id->status (:id %)))) actions)))

;;; --------------------------------------------------- Usages -----------------------------------------------------

(defn- definitions
  "The definition each of the HTTP `actions` runs, merged with its service among `services`, the services by entity id,
  by id; none for an action whose definition or service is wrong."
  [actions services]
  (into {}
        (keep (fn [action]
                (try
                  [(:id action) (:definition (resolved action services))]
                  (catch ExceptionInfo e
                    (when-not (:definition-errors (ex-data e))
                      (throw e))))))
        actions))

(defmethod http-request/usages :actions
  [_consumer]
  (let [actions        (actions/http-actions {:archived? false})
        id->definition (definitions actions (services-of actions))]
    (reduce (fn [usages {:keys [id] action-name :name}]
              (let [{:keys [service] :as definition} (id->definition id)]
                (reduce (fn [usages kind]
                          (reduce #(update-in %1 [service kind %2] (fnil conj []) {:id id :name action-name})
                                  usages
                                  (get definition kind)))
                        usages
                        [:secrets :variables])))
            {}
            actions)))

(defmethod http-request/service-usages :actions
  [_consumer entity-ids]
  (let [wanted (set entity-ids)]
    (reduce (fn [usages {:keys [id] action-name :name :as action}]
              (let [service (get-in action [:http_action :service])]
                (cond-> usages
                  (wanted service) (update service (fnil conj []) {:id id :name action-name}))))
            {}
            (actions/http-actions {}))))

(defenterprise dependencies-by-id
  "The dependencies of each of the HTTP `actions`, by its id, as `{entity-type #{entity-id}}`: its service, which
  depends on the secrets and variables stored under it, read for all of them at once."
  :feature :data-apps
  [actions]
  (let [services (services-of actions)]
    (into {}
          (map (fn [{:keys [id] :as action}]
                 [id {:http-action-service (if-let [stored (services (get-in action [:http_action :service]))]
                                             #{(:id stored)}
                                             #{})}]))
          actions)))
