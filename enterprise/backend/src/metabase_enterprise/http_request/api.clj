(ns metabase-enterprise.http-request.api
  "`/api/ee/http-service/` endpoints: the services that HTTP actions call, which only an import writes, and the secrets
  and variables of each, which their requests refer to by name. Superusers only, and outside the data-app scope."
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
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(mr/def ::service
  "A service as the API returns it: its columns, how many actions name it, archived ones included, whether it can run,
  and why not as `:status_reasons`: a secret or variable that it or its actions use has no value, or this instance
  can't sign the user's identity it sends. Nobody can change it."
  [:merge ::http-request.schema/service
   [:map
    [:action_count   [:int {:min 0}]]
    [:status         [:enum "ok" "needs-setup"]]
    [:status_reasons [:sequential :string]]
    [:can_write      [:= false]]]])

(mr/def ::stored
  "What a response adds to the columns of a stored secret or variable: whether it is set, which one that a service or
  its items use but nobody gave a value isn't, its creator, and the actions that use its name, archived ones left out."
  [:map {:closed true}
   [:set     :boolean]
   [:creator {:optional true} [:maybe :metabase.users.schema/user]]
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
  [:merge ::http-request.schema/secret ::stored])

(mr/def ::variable
  "A variable as the API returns it."
  [:merge ::http-request.schema/variable ::stored])

(def ^:private secrets
  "The secrets: their model, their key in a service's names, and their write functions."
  {:model   :model/HttpRequestSecret
   :names   :secrets
   :create! models/create-http-request-secrets!
   :update! models/update-http-request-secrets!
   :delete! models/delete-http-request-secrets!})

(def ^:private variables
  "The variables: their model, their key in a service's names, and their write functions."
  {:model   :model/HttpRequestVariable
   :names   :variables
   :create! models/create-http-request-variables!
   :update! models/update-http-request-variables!
   :delete! models/delete-http-request-variables!})

(defn- used-names
  "The names of the secrets and variables that `service` lists or uses, or that the items of `usages`, what
  [[http-request/all-usages]] answers, use of it: `{:secrets #{...} :variables #{...}}`."
  [service usages]
  (merge-with into
              (http-request.service/names service)
              (update-vals (get usages (:entity_id service)) (comp set keys))))

(defn- presented-services
  "`services` as the API returns them, reading for all of them at once the actions that name them, which of the names
  they use have a value, and whether this instance can sign the user's identity."
  [services]
  (let [usages          (http-request/all-usages)
        actions         (http-request/all-service-usages (mapv :entity_id services))
        names           (into {} (map (juxt :entity_id #(used-names % usages))) services)
        set-ids         (http-request/ids-by-name names)
        identity-errors (delay (http-request/identity-setup-errors))]
    (for [{:keys [entity_id request variables] :as service} (http-request.db/hydrate-services services)
          :let [used     (names entity_id)
                defaults (into #{} (comp (filter #(contains? % :default)) (map :name)) variables)
                unset    (fn [kind has-value?]
                           (sort (remove #(or (get-in set-ids [kind [entity_id %]]) (has-value? %)) (kind used))))
                reasons  (http-request/setup-reasons
                          {:unset-secrets   (unset :secrets (constantly false))
                           :unset-variables (unset :variables defaults)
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
  "`rows`, stored rows of `kind`, as the API returns them: with their creator, whether they are set, and the actions
  that use their names among `usages`, what [[http-request/all-usages]] answers."
  [{:keys [model names]} usages rows]
  (let [unset (if (seq rows) (http-request.db/unset-ids model (mapv :id rows)) #{})]
    (mapv (fn [{:keys [id service_entity_id] row-name :name :as row}]
            (assoc row
                   :set     (not (unset id))
                   :actions (get-in usages [service_entity_id names row-name] [])))
          (http-request.db/hydrate-creators rows))))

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
  does. A name that the row gives up, or that it stops setting, keeps a row that isn't set while something uses it,
  and only then."
  [{:keys [model update!] :as kind} id row-id body]
  (let [entity-id (service-entity-id id)]
    (api/check-404 (http-request.db/stored-row model entity-id row-id))
    (update! [(assoc body :id row-id)])
    (u/prog1 (present kind entity-id row-id)
      (http-request/sync-used-names!))))

(defn- delete-row!
  "Delete the row of `kind` with `row-id` of the service with `id`, a 404 for no row. Its name keeps a row that isn't
  set while something uses it."
  [{:keys [model delete!]} id row-id]
  (api/check-404 (http-request.db/stored-row model (service-entity-id id) row-id))
  (delete! [row-id])
  (http-request/sync-used-names!)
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
  "Delete a secret of the service with `id`. Items that use its name see it as not set, and its name keeps a secret
  that isn't set while something uses it."
  [{:keys [id secret-id]} :- [:map {:closed true}
                              [:id        ms/PositiveInt]
                              [:secret-id ms/PositiveInt]]]
  (delete-row! secrets id secret-id))

(api.macros/defendpoint :get "/:id/variable" :- [:sequential [:or ::variable ::not-set]]
  "The variables of the service with `id`, followed by the names that it or its items use and no variable of it has."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (list-rows variables id))

(api.macros/defendpoint :get "/:id/variable/:variable-id" :- ::variable
  "The variable with `variable-id` of the service with `id`."
  [{:keys [id variable-id]} :- [:map {:closed true}
                                [:id          ms/PositiveInt]
                                [:variable-id ms/PositiveInt]]]
  (present variables (service-entity-id id) variable-id))

(api.macros/defendpoint :post "/:id/variable" :- ::variable
  "Create a variable of the service with `id`."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   body :- [:map {:closed true}
            [:name  ::http-request.schema/name]
            [:value :string]]]
  (create-row! variables id body))

(api.macros/defendpoint :put "/:id/variable/:variable-id" :- ::variable
  "Update a variable of the service with `id`. A null value unsets it, so that the default its service lists applies."
  [{:keys [id variable-id]} :- [:map {:closed true}
                                [:id          ms/PositiveInt]
                                [:variable-id ms/PositiveInt]]
   _query-params
   body :- [:map {:closed true}
            [:name  {:optional true} ::http-request.schema/name]
            [:value {:optional true} [:maybe :string]]]]
  (update-row! variables id variable-id body))

(api.macros/defendpoint :delete "/:id/variable/:variable-id" :- ::api/generic-204-no-content
  "Delete a variable of the service with `id`. Items that use its name see it as not set, and its name keeps a
  variable that isn't set while something uses it."
  [{:keys [id variable-id]} :- [:map {:closed true}
                                [:id          ms/PositiveInt]
                                [:variable-id ms/PositiveInt]]]
  (delete-row! variables id variable-id))

(def routes
  "`/api/ee/http-service` routes."
  (api.macros/ns-handler *ns* api/+check-superuser +auth))
