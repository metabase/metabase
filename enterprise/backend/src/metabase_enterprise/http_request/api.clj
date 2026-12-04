(ns metabase-enterprise.http-request.api
  "`/api/ee/http-request/` endpoints: the secrets and env values that HTTP requests refer to by name. Superusers only,
  and outside the data-app scope."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase-enterprise.http-request.db :as http-request.db]
   [metabase-enterprise.http-request.models :as models]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.users.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(mr/def ::used-by
  "The items that use a name, as the consumers of [[http-request/usages]] list them, an env item with the default it
  falls back to while the env value isn't set."
  [:sequential [:map {:closed true}
                [:id      ms/PositiveInt]
                [:name    :string]
                [:default {:optional true} :string]]])

(mr/def ::usage
  "What a response adds to the columns of a stored secret or env value: that it is set, the items that use its name, and
  its creator."
  [:map {:closed true}
   [:set     [:= true]]
   [:used_by ::used-by]
   [:creator {:optional true} [:maybe :metabase.users.schema/user]]])

(mr/def ::not-set
  "A name that items use and no stored secret or env value has."
  [:map {:closed true}
   [:name    :string]
   [:set     [:= false]]
   [:used_by ::used-by]])

(mr/def ::secret
  "A secret as the API returns it, without its value."
  [:merge ::http-request.schema/secret ::usage])

(mr/def ::env
  "An env value as the API returns it."
  [:merge ::http-request.schema/env ::usage])

(defn- with-usage
  "`rows`, stored secrets or env values, as the API returns them: with their creator, set, and with the items of
  `name->used-by` that use their names."
  [name->used-by rows]
  (mapv #(assoc % :set true :used_by (get name->used-by (:name %) []))
        (http-request.db/hydrate-creators rows)))

(defn- listed
  "`rows`, stored secrets or env values, as the API lists them, followed by a not-set row for each name of
  `name->used-by` that none of them has."
  [rows name->used-by]
  (let [stored (into #{} (map :name) rows)]
    (into (with-usage name->used-by rows)
          (for [[used-name used-by] (sort-by key name->used-by)
                :when               (not (contains? stored used-name))]
            {:name used-name :set false :used_by used-by}))))

(def ^:private secrets
  "The secrets: their model, their key in [[http-request/all-usages]], and their write functions."
  {:model   :model/HttpRequestSecret
   :usages  :secrets
   :create! models/create-http-request-secrets!
   :update! models/update-http-request-secrets!
   :delete! models/delete-http-request-secrets!})

(def ^:private env-values
  "The env values: their model, their key in [[http-request/all-usages]], and their write functions."
  {:model   :model/HttpRequestEnv
   :usages  :env
   :create! models/create-http-request-envs!
   :update! models/update-http-request-envs!
   :delete! models/delete-http-request-envs!})

(defn- list-rows
  "The stored rows of `kind` as the API lists them, followed by the names that items use and none of them has."
  [{:keys [model usages]}]
  (listed (http-request.db/stored-rows model) (usages (http-request/all-usages))))

(defn- present
  "The stored row of `kind` with `id` as the API returns it, with the items that use its name; a 404 for no row."
  [{:keys [model usages]} id]
  (first (with-usage (usages (http-request/all-usages)) [(api/check-404 (http-request.db/stored-row model id))])))

(defn- create-row!
  "Create a row of `kind` from `body`, as the current user's, and return it as the API does."
  [{:keys [create!] :as kind} body]
  (let [[{:keys [id]}] (create! [(assoc body :creator_id api/*current-user-id*)])]
    (present kind id)))

(defn- update-row!
  "Apply `body` to the row of `kind` with `id`, a 404 for no row, and return it as the API does."
  [{:keys [model update!] :as kind} id body]
  (api/check-404 (http-request.db/stored-row model id))
  (update! [(assoc body :id id)])
  (present kind id))

(defn- delete-row!
  "Delete the row of `kind` with `id`, a 404 for no row."
  [{:keys [model delete!]} id]
  (api/check-404 (http-request.db/stored-row model id))
  (delete! [id])
  api/generic-204-no-content)

(api.macros/defendpoint :get "/secret" :- [:sequential [:or ::secret ::not-set]]
  "The secrets that HTTP requests can use, without their values, followed by the names that items use and no secret
  has."
  []
  (api/check-superuser)
  (list-rows secrets))

(api.macros/defendpoint :get "/secret/:id" :- ::secret
  "The secret with `id`, without its value."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/check-superuser)
  (present secrets id))

(api.macros/defendpoint :post "/secret" :- ::secret
  "Create a secret, which HTTP requests send only to its allowed hosts and which is never returned."
  [_route-params
   _query-params
   body :- [:map {:closed true}
            [:name          ::http-request.schema/name]
            [:value         ms/NonBlankString]
            [:allowed_hosts ::http-request.schema/allowed-hosts]]]
  (api/check-superuser)
  (create-row! secrets body))

(api.macros/defendpoint :put "/secret/:id" :- ::secret
  "Update a secret. A blank or missing value keeps the stored one, unless the allowed hosts change: then the value is
  required."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   body :- [:map {:closed true}
            [:name          {:optional true} ::http-request.schema/name]
            [:value         {:optional true} [:maybe :string]]
            [:allowed_hosts {:optional true} ::http-request.schema/allowed-hosts]]]
  (api/check-superuser)
  (update-row! secrets id (cond-> body (str/blank? (:value body)) (dissoc :value))))

(api.macros/defendpoint :delete "/secret/:id" :- ::api/generic-204-no-content
  "Delete a secret. Items that use its name see it as not set."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/check-superuser)
  (delete-row! secrets id))

(api.macros/defendpoint :get "/env" :- [:sequential [:or ::env ::not-set]]
  "The env values that HTTP requests can use, followed by the names that items use and no env value has."
  []
  (api/check-superuser)
  (list-rows env-values))

(api.macros/defendpoint :get "/env/:id" :- ::env
  "The env value with `id`."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/check-superuser)
  (present env-values id))

(api.macros/defendpoint :post "/env" :- ::env
  "Create an env value."
  [_route-params
   _query-params
   body :- [:map {:closed true}
            [:name  ::http-request.schema/name]
            [:value :string]]]
  (api/check-superuser)
  (create-row! env-values body))

(api.macros/defendpoint :put "/env/:id" :- ::env
  "Update an env value."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   body :- [:map {:closed true}
            [:name  {:optional true} ::http-request.schema/name]
            [:value {:optional true} :string]]]
  (api/check-superuser)
  (update-row! env-values id body))

(api.macros/defendpoint :delete "/env/:id" :- ::api/generic-204-no-content
  "Delete an env value. Items that use its name see it as not set."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/check-superuser)
  (delete-row! env-values id))

(def routes
  "`/api/ee/http-request` routes."
  (api.macros/ns-handler *ns* +auth))
