(ns metabase-enterprise.http-request.api
  "`/api/ee/http-service/` endpoints: the services that HTTP actions call, which only an import writes, and the secrets
  and env values of each, which their requests refer to by name. Superusers only, and outside the data-app scope."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase-enterprise.http-request.db :as http-request.db]
   [metabase-enterprise.http-request.models :as models]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase-enterprise.http-request.service :as http-request.service]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.users.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(mr/def ::service
  "A service as the API returns it: its columns, how many actions name it, archived ones included, whether it can run,
  and why not as `:status_reasons`: a secret or env value that it or its actions use has no value, or this instance
  can't sign the user's identity it sends. Nobody can change it."
  [:merge ::http-request.schema/service
   [:map
    [:action_count   [:int {:min 0}]]
    [:status         [:enum "ok" "needs-setup"]]
    [:status_reasons [:sequential :string]]
    [:can_write      [:= false]]]])

(mr/def ::stored
  "What a response adds to the columns of a stored secret or env value: that it is set, its creator, and the actions
  that use its name, archived ones left out."
  [:map {:closed true}
   [:set     [:= true]]
   [:creator {:optional true} [:maybe :metabase.users.schema/user]]
   [:actions [:sequential [:map {:closed true}
                           [:id   ms/PositiveInt]
                           [:name :string]]]]])

(mr/def ::not-set
  "A name that a service or its items use and no stored secret or env value of the service has, by its name only."
  [:map {:closed true}
   [:name :string]
   [:set  [:= false]]])

(mr/def ::secret
  "A secret as the API returns it, without its value."
  [:merge ::http-request.schema/secret ::stored])

(mr/def ::env
  "An env value as the API returns it."
  [:merge ::http-request.schema/env ::stored])

(def ^:private secrets
  "The secrets: their model, their key in a service's names, and their write functions."
  {:model   :model/HttpRequestSecret
   :names   :secrets
   :create! models/create-http-request-secrets!
   :update! models/update-http-request-secrets!
   :delete! models/delete-http-request-secrets!})

(def ^:private env-values
  "The env values: their model, their key in a service's names, and their write functions."
  {:model   :model/HttpRequestEnv
   :names   :env
   :create! models/create-http-request-envs!
   :update! models/update-http-request-envs!
   :delete! models/delete-http-request-envs!})

(defn- used-names
  "The names of the secrets and env values that `service` lists or uses, or that the items of `usages`, what
  [[http-request/all-usages]] answers, use of it: `{:secrets #{...} :env #{...}}`."
  [service usages]
  (merge-with into
              (http-request.service/names service)
              (update-vals (get usages (:entity_id service)) (comp set keys))))

(defn- presented-services
  "`services` as the API returns them, reading for all of them at once the actions that name them, which of the names
  they use have a value, and whether this instance can sign the user's identity."
  [services]
  (let [entity-ids      (mapv :entity_id services)
        usages          (http-request/all-usages)
        actions         (http-request/all-service-usages entity-ids)
        stored          (fn [model]
                          (into #{} (map (juxt :service_entity_id :name)) (http-request.db/stored-rows model entity-ids)))
        secret-set      (stored :model/HttpRequestSecret)
        env-set         (stored :model/HttpRequestEnv)
        identity-errors (delay (http-request/identity-setup-errors))]
    (for [{:keys [entity_id env request] :as service} (http-request.db/hydrate-services services)
          :let [names    (used-names service usages)
                defaults (into #{} (comp (filter #(contains? % :default)) (map :name)) env)
                reasons  (http-request/setup-reasons
                          {:unset-secrets   (sort (remove #(secret-set [entity_id %]) (:secrets names)))
                           :unset-env       (sort (remove #(or (env-set [entity_id %]) (defaults %)) (:env names)))
                           :identity-errors (if (:sign_identity request) @identity-errors [])})]]
      (assoc service
             :action_count   (count (get actions entity_id))
             :status         (if (seq reasons) "needs-setup" "ok")
             :status_reasons reasons))))

(defn- present-service
  "The service with `id` as the API returns it; a 404 for none."
  [id]
  (first (presented-services [(api/check-404 (http-request.db/service id))])))

(api.macros/defendpoint :get "/" :- [:sequential ::service]
  "The services of this worktree, in name order."
  []
  (vec (presented-services (http-request.db/services))))

(api.macros/defendpoint :get "/:id" :- ::service
  "The service with `id`."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (present-service id))

(defn- service-entity-id
  "The entity id of the service with `id`; a 404 for none."
  [id]
  (:entity_id (api/check-404 (http-request.db/service id))))

(defn- presented
  "`rows`, stored rows of `kind`, as the API returns them: set, with their creator and the actions that use their
  names among `usages`, what [[http-request/all-usages]] answers."
  [{:keys [names]} usages rows]
  (mapv (fn [{:keys [service_entity_id] row-name :name :as row}]
          (assoc row :set true :actions (get-in usages [service_entity_id names row-name] [])))
        (http-request.db/hydrate-creators rows)))

(defn- list-rows
  "The stored rows of `kind` of the service with `id` as the API lists them, followed by a not-set row for each name that
  the service or its items use and none of them has; a 404 for no service."
  [{:keys [model names] :as kind} id]
  (let [service (api/check-404 (http-request.db/service id))
        rows    (http-request.db/stored-rows model [(:entity_id service)])
        stored  (into #{} (map :name) rows)
        usages  (http-request/all-usages)]
    (into (presented kind usages rows)
          (for [used-name (sort (names (used-names service usages)))
                :when     (not (contains? stored used-name))]
            {:name used-name :set false}))))

(defn- present
  "The stored row of `kind` with `row-id` of the service with `entity-id` as the API returns it; a 404 for no row."
  [{:keys [model] :as kind} entity-id row-id]
  (first (presented kind (http-request/all-usages) [(api/check-404 (http-request.db/stored-row model entity-id row-id))])))

(defn- create-row!
  "Create a row of `kind` of the service with `id` from `body`, as the current user's, and return it as the API does."
  [{:keys [create!] :as kind} id body]
  (let [entity-id      (service-entity-id id)
        [{row-id :id}] (create! [(assoc body :service_entity_id entity-id :creator_id api/*current-user-id*)])]
    (present kind entity-id row-id)))

(defn- update-row!
  "Apply `body` to the row of `kind` with `row-id` of the service with `id`, a 404 for no row, and return it as the API
  does."
  [{:keys [model update!] :as kind} id row-id body]
  (let [entity-id (service-entity-id id)]
    (api/check-404 (http-request.db/stored-row model entity-id row-id))
    (update! [(assoc body :id row-id)])
    (present kind entity-id row-id)))

(defn- delete-row!
  "Delete the row of `kind` with `row-id` of the service with `id`, a 404 for no row."
  [{:keys [model delete!]} id row-id]
  (api/check-404 (http-request.db/stored-row model (service-entity-id id) row-id))
  (delete! [row-id])
  api/generic-204-no-content)

(api.macros/defendpoint :get "/:id/secret" :- [:sequential [:or ::secret ::not-set]]
  "The secrets of the service with `id`, without their values, followed by the names that it or its items use and no
  secret of it has."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (list-rows secrets id))

(api.macros/defendpoint :get "/:id/secret/:secret-id" :- ::secret
  "The secret with `secret-id` of the service with `id`, without its value."
  [{:keys [id secret-id]} :- [:map {:closed true}
                              [:id        ms/PositiveInt]
                              [:secret-id ms/PositiveInt]]]
  (present secrets (service-entity-id id) secret-id))

(api.macros/defendpoint :post "/:id/secret" :- ::secret
  "Create a secret of the service with `id`, which HTTP requests send only to its allowed hosts and which is never
  returned."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   body :- [:map {:closed true}
            [:name          ::http-request.schema/name]
            [:value         ms/NonBlankString]
            [:allowed_hosts ::http-request.schema/allowed-hosts]]]
  (create-row! secrets id body))

(api.macros/defendpoint :put "/:id/secret/:secret-id" :- ::secret
  "Update a secret of the service with `id`. A blank or missing value keeps the stored one, unless the allowed hosts
  change: then the value is required."
  [{:keys [id secret-id]} :- [:map {:closed true}
                              [:id        ms/PositiveInt]
                              [:secret-id ms/PositiveInt]]
   _query-params
   body :- [:map {:closed true}
            [:name          {:optional true} ::http-request.schema/name]
            [:value         {:optional true} [:maybe :string]]
            [:allowed_hosts {:optional true} ::http-request.schema/allowed-hosts]]]
  (update-row! secrets id secret-id (cond-> body (str/blank? (:value body)) (dissoc :value))))

(api.macros/defendpoint :delete "/:id/secret/:secret-id" :- ::api/generic-204-no-content
  "Delete a secret of the service with `id`. Items that use its name see it as not set."
  [{:keys [id secret-id]} :- [:map {:closed true}
                              [:id        ms/PositiveInt]
                              [:secret-id ms/PositiveInt]]]
  (delete-row! secrets id secret-id))

(api.macros/defendpoint :get "/:id/env" :- [:sequential [:or ::env ::not-set]]
  "The env values of the service with `id`, followed by the names that it or its items use and no env value of it has."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (list-rows env-values id))

(api.macros/defendpoint :get "/:id/env/:env-id" :- ::env
  "The env value with `env-id` of the service with `id`."
  [{:keys [id env-id]} :- [:map {:closed true}
                           [:id     ms/PositiveInt]
                           [:env-id ms/PositiveInt]]]
  (present env-values (service-entity-id id) env-id))

(api.macros/defendpoint :post "/:id/env" :- ::env
  "Create an env value of the service with `id`."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   body :- [:map {:closed true}
            [:name  ::http-request.schema/name]
            [:value :string]]]
  (create-row! env-values id body))

(api.macros/defendpoint :put "/:id/env/:env-id" :- ::env
  "Update an env value of the service with `id`."
  [{:keys [id env-id]} :- [:map {:closed true}
                           [:id     ms/PositiveInt]
                           [:env-id ms/PositiveInt]]
   _query-params
   body :- [:map {:closed true}
            [:name  {:optional true} ::http-request.schema/name]
            [:value {:optional true} :string]]]
  (update-row! env-values id env-id body))

(api.macros/defendpoint :delete "/:id/env/:env-id" :- ::api/generic-204-no-content
  "Delete an env value of the service with `id`. Items that use its name see it as not set."
  [{:keys [id env-id]} :- [:map {:closed true}
                           [:id     ms/PositiveInt]
                           [:env-id ms/PositiveInt]]]
  (delete-row! env-values id env-id))

(def routes
  "`/api/ee/http-service` routes."
  (api.macros/ns-handler *ns* api/+check-superuser +auth))
