(ns metabase-enterprise.http-request.api
  "`/api/ee/http-service/` endpoints: the services that HTTP actions call, which only an import or the sync of the
  built-in services writes, and the secrets and variables of each, which their requests refer to by name. Superusers
  only, and outside the data-app scope."
  (:require
   [clojure.string :as str]
   [malli.util :as mut]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase-enterprise.http-request.db :as http-request.db]
   [metabase-enterprise.http-request.models :as models]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase-enterprise.http-request.service :as http-request.service]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(mr/def ::service
  "A service as the API returns it: its columns, how many actions name it, archived ones left out, whether it can run,
  and why not as `:status_reasons`: a secret or variable that it or its actions use has no value, or this instance
  can't sign the user's identity it sends. Nobody can change it."
  [:merge ::http-request.schema/service
   [:map
    [:secrets        {:optional true} [:maybe [:sequential ::http-request.schema/service.secret]]]
    [:variables      {:optional true} [:maybe [:sequential ::http-request.schema/service.variable]]]
    [:request        ::http-request.schema/service.request]
    [:response       {:optional true} [:maybe ::http-request.schema/response]]
    [:created_at     ms/TemporalInstant]
    [:updated_at     ms/TemporalInstant]
    [:action_count   [:int {:min 0}]]
    [:status         [:enum "ok" "needs-setup"]]
    [:status_reasons [:sequential :string]]
    [:can_write      [:= false]]]])

(mr/def ::stored
  "What a response adds to the columns of a stored secret or variable: whether it is set, which one that a service or
  its items use but nobody gave a value isn't, its creator, and the actions that use its name, archived ones left out."
  [:map {:closed true}
   [:set     :boolean]
   [:creator {:optional true} [:maybe [:map
                                       [:id          ms/PositiveInt]
                                       [:common_name :string]]]]
   [:actions [:sequential [:map {:closed true}
                           [:id   ms/PositiveInt]
                           [:name :string]]]]])

(mr/def ::not-set
  "A name that a service or its items use and no stored secret or variable of the service has, such as one that
  differs only in case from a stored one's, by its name only."
  [:map {:closed true}
   [:name :string]
   [:set  [:= false]]])

(mr/def ::secret
  "A secret as the API returns it, without its value."
  [:merge (mut/required-keys ::http-request.schema/secret [:name :allowed_hosts :created_at :updated_at]) ::stored])

(mr/def ::variable
  "A variable as the API returns it."
  [:merge (mut/required-keys ::http-request.schema/variable [:name :value :created_at :updated_at]) ::stored])

(defn- presented-services
  "`services` as the API returns them, reading for all of them at once the actions that name them, which of the names
  they use have a value, and whether this instance can sign the user's identity."
  [services]
  (let [usages          (http-request/usages #{})
        names           (into {} (map (juxt :entity_id #(http-request.service/names % usages))) services)
        set-names       (http-request/set-names names)
        identity-errors (delay (http-request/identity-setup-errors))]
    (for [{:keys [entity_id request variables] :as service} services
          :let [reasons (http-request/setup-reasons
                         {:service-eid     entity_id
                          :used            (names entity_id)
                          :defaults        (into #{} (comp (filter #(contains? % :default)) (map :name)) variables)
                          :sign-identity?  (:sign_identity request)
                          :set-names       set-names
                          :identity-errors identity-errors})]]
      (assoc service
             :action_count   (get-in usages [entity_id :action-count] 0)
             :status         (if (seq reasons) "needs-setup" "ok")
             :status_reasons reasons
             :can_write      false))))

(api.macros/defendpoint :get "/" :- [:sequential ::service]
  "The services of this worktree, in name order."
  []
  (vec (presented-services (http-request.db/services))))

(api.macros/defendpoint :get "/:id" :- ::service
  "The service with `id`."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (first (presented-services [(api/check-404 (http-request.db/service id))])))

(defn- service-entity-id
  "The entity id of the service with `id`; a 404 for none."
  [id]
  (:entity_id (api/check-404 (http-request.db/service id))))

(defn- presented
  "`rows`, stored rows of `kind`, `:secrets` or `:variables`, as the API returns them: with their creator, whether they
  are set, and the actions that use their names among `usages`, what [[http-request/usages]] answers."
  [kind usages rows]
  (let [unset (http-request.db/unset-ids (:model (models/kinds kind)) (mapv :id rows))]
    (mapv (fn [{:keys [id service_entity_id] row-name :name :as row}]
            (assoc row
                   :set     (not (unset id))
                   :actions (get-in usages [service_entity_id kind row-name] [])))
          (http-request.db/hydrate-creators rows))))

(defn- list-rows
  "The stored rows of `kind` of the service with `id` as the API lists them, followed by a not-set row for each name that
  the service or its items use and none of them has; a 404 for no service."
  [kind id]
  (let [service (api/check-404 (http-request.db/service id))
        rows    (http-request.db/stored-rows (:model (models/kinds kind)) [(:entity_id service)])
        stored  (into #{} (map :name) rows)
        usages  (http-request/usages #{})]
    (into (presented kind usages rows)
          (for [used-name (sort (kind (http-request.service/names service usages)))
                :when     (not (contains? stored used-name))]
            {:name used-name :set false}))))

(defn- present
  "The stored row of `kind` with `row-id` of the service with `entity-id` as the API returns it; a 404 for no row."
  [kind entity-id row-id]
  (first (presented kind
                    (http-request/usages #{})
                    [(api/check-404 (http-request.db/stored-row (:model (models/kinds kind)) entity-id row-id))])))

(defn- create-row!
  "Create a row of `kind` of the service with `id` from `body`, as the current user's, and return it as the API does."
  [kind id body]
  (let [{:keys [create!]} (models/kinds kind)
        entity-id         (service-entity-id id)
        [{row-id :id}] (create! [(assoc body :service_entity_id entity-id :creator_id api/*current-user-id*)])]
    (present kind entity-id row-id)))

(defn- update-row!
  "Apply `body` to the row of `kind` with `row-id` of the service with `id`, a 404 for no row, and return it as the API
  does. A name that the row gives up, or that it stops setting, keeps a row that isn't set while something uses it,
  and only then."
  [kind id row-id body]
  (let [{:keys [model update!]} (models/kinds kind)
        entity-id               (service-entity-id id)]
    (api/check-404 (http-request.db/stored-row model entity-id row-id))
    (update! [(assoc body :id row-id)])
    (u/prog1 (present kind entity-id row-id)
      (http-request/sync-used-names!))))

(defn- delete-row!
  "Delete the row of `kind` with `row-id` of the service with `id`, a 404 for no row. Its name keeps a row that isn't
  set while something uses it."
  [kind id row-id]
  (let [{:keys [model delete!]} (models/kinds kind)]
    (api/check-404 (http-request.db/stored-row model (service-entity-id id) row-id))
    (delete! [row-id]))
  (http-request/sync-used-names!)
  api/generic-204-no-content)

(api.macros/defendpoint :get "/:id/secret" :- [:sequential [:or ::secret ::not-set]]
  "The secrets of the service with `id`, without their values, followed by the names that it or its items use and no
  secret of it has."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (list-rows :secrets id))

(api.macros/defendpoint :get "/:id/secret/:secret-id" :- ::secret
  "The secret with `secret-id` of the service with `id`, without its value."
  [{:keys [id secret-id]} :- [:map {:closed true}
                              [:id        ms/PositiveInt]
                              [:secret-id ms/PositiveInt]]]
  (present :secrets (service-entity-id id) secret-id))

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
  (create-row! :secrets id body))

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
  (update-row! :secrets id secret-id (cond-> body (str/blank? (:value body)) (dissoc :value))))

(api.macros/defendpoint :delete "/:id/secret/:secret-id" :- ::api/generic-204-no-content
  "Delete a secret of the service with `id`. Items that use its name see it as not set, and its name keeps a secret
  that isn't set while something uses it."
  [{:keys [id secret-id]} :- [:map {:closed true}
                              [:id        ms/PositiveInt]
                              [:secret-id ms/PositiveInt]]]
  (delete-row! :secrets id secret-id))

(api.macros/defendpoint :get "/:id/variable" :- [:sequential [:or ::variable ::not-set]]
  "The variables of the service with `id`, followed by the names that it or its items use and no variable of it has."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (list-rows :variables id))

(api.macros/defendpoint :get "/:id/variable/:variable-id" :- ::variable
  "The variable with `variable-id` of the service with `id`."
  [{:keys [id variable-id]} :- [:map {:closed true}
                                [:id          ms/PositiveInt]
                                [:variable-id ms/PositiveInt]]]
  (present :variables (service-entity-id id) variable-id))

(api.macros/defendpoint :post "/:id/variable" :- ::variable
  "Create a variable of the service with `id`."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   body :- [:map {:closed true}
            [:name  ::http-request.schema/name]
            [:value :string]]]
  (create-row! :variables id body))

(api.macros/defendpoint :put "/:id/variable/:variable-id" :- ::variable
  "Update a variable of the service with `id`. A null value unsets it, so that the default its service lists applies."
  [{:keys [id variable-id]} :- [:map {:closed true}
                                [:id          ms/PositiveInt]
                                [:variable-id ms/PositiveInt]]
   _query-params
   body :- [:map {:closed true}
            [:name  {:optional true} ::http-request.schema/name]
            [:value {:optional true} [:maybe :string]]]]
  (update-row! :variables id variable-id body))

(api.macros/defendpoint :delete "/:id/variable/:variable-id" :- ::api/generic-204-no-content
  "Delete a variable of the service with `id`. Items that use its name see it as not set, and its name keeps a
  variable that isn't set while something uses it."
  [{:keys [id variable-id]} :- [:map {:closed true}
                                [:id          ms/PositiveInt]
                                [:variable-id ms/PositiveInt]]]
  (delete-row! :variables id variable-id))

(def routes
  "`/api/ee/http-service` routes."
  (api.macros/ns-handler *ns* api/+check-superuser +auth))
