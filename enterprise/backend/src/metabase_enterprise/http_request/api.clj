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
  "The items that use a name, as the consumers of [[http-request/usages]] list them."
  [:sequential [:map {:closed true}
                [:id   ms/PositiveInt]
                [:name :string]]])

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

(def ^:private kinds
  "Each kind of named value by its route segment: its model, its key in [[http-request/all-usages]], its write
  functions, and the bodies its create and update take."
  {"secret" {:model   :model/HttpRequestSecret
             :usages  :secrets
             :create! models/create-http-request-secrets!
             :update! models/update-http-request-secrets!
             :delete! models/delete-http-request-secrets!
             :create  [:map {:closed true}
                       [:name          ::http-request.schema/name]
                       [:value         ms/NonBlankString]
                       [:allowed_hosts ::http-request.schema/allowed-hosts]]
             :update  [:map {:closed true}
                       [:name          {:optional true} ::http-request.schema/name]
                       [:value         {:optional true} [:maybe :string]]
                       [:allowed_hosts {:optional true} ::http-request.schema/allowed-hosts]]}
   "env"    {:model   :model/HttpRequestEnv
             :usages  :env
             :create! models/create-http-request-envs!
             :update! models/update-http-request-envs!
             :delete! models/delete-http-request-envs!
             :create  [:map {:closed true}
                       [:name  ::http-request.schema/name]
                       [:value :string]]
             :update  [:map {:closed true}
                       [:name  {:optional true} ::http-request.schema/name]
                       [:value {:optional true} :string]]}})

(defn- present
  "The stored row of `kind` with `id` as the API returns it, with the items that use its name; a 404 for no row."
  [{:keys [model usages]} id]
  (first (with-usage (usages (http-request/all-usages)) [(api/check-404 (http-request.db/stored-row model id))])))

(defn- body-of
  "`body` checked against the `schema-key` body of `kind`, a 400 naming each bad key otherwise."
  [kind schema-key body]
  (api.macros/decode-and-validate-params :body (schema-key kind) body))

(api.macros/defendpoint :get "/:kind" :- [:sequential [:or ::secret ::env ::not-set]]
  "The secrets or env values that HTTP requests can use, secrets without their values, followed by the names that items
  use and none of them has."
  [{:keys [kind]} :- [:map {:closed true}
                      [:kind [:enum "secret" "env"]]]]
  (api/check-superuser)
  (let [{:keys [model usages]} (kinds kind)]
    (listed (http-request.db/stored-rows model) (usages (http-request/all-usages)))))

(api.macros/defendpoint :get "/:kind/:id" :- [:or ::secret ::env]
  "The secret or env value with `id`, a secret without its value."
  [{:keys [kind id]} :- [:map {:closed true}
                         [:kind [:enum "secret" "env"]]
                         [:id   ms/PositiveInt]]]
  (api/check-superuser)
  (present (kinds kind) id))

(api.macros/defendpoint :post "/:kind" :- [:or ::secret ::env]
  "Create a secret, which HTTP requests send only to its allowed hosts and which is never returned, or an env value."
  [{:keys [kind]} :- [:map {:closed true}
                      [:kind [:enum "secret" "env"]]]
   _query-params
   body :- [:map {:closed false}]]
  (api/check-superuser)
  (let [{:keys [create!] :as kind} (kinds kind)
        [{:keys [id]}]             (create! [(assoc (body-of kind :create body) :creator_id api/*current-user-id*)])]
    (present kind id)))

(api.macros/defendpoint :put "/:kind/:id" :- [:or ::secret ::env]
  "Update a secret or env value. A blank or missing secret value keeps the stored one, unless the allowed hosts change:
  then the value is required."
  [{:keys [kind id]} :- [:map {:closed true}
                         [:kind [:enum "secret" "env"]]
                         [:id   ms/PositiveInt]]
   _query-params
   body :- [:map {:closed false}]]
  (api/check-superuser)
  (let [{:keys [model update!] :as kind} (kinds kind)
        body                             (body-of kind :update body)]
    (api/check-404 (http-request.db/stored-row model id))
    (update! [(cond-> (assoc body :id id)
                (and (= model :model/HttpRequestSecret) (str/blank? (:value body))) (dissoc :value))])
    (present kind id)))

(api.macros/defendpoint :delete "/:kind/:id" :- ::api/generic-204-no-content
  "Delete a secret or env value. Items that use its name see it as not set."
  [{:keys [kind id]} :- [:map {:closed true}
                         [:kind [:enum "secret" "env"]]
                         [:id   ms/PositiveInt]]]
  (api/check-superuser)
  (let [{:keys [model delete!]} (kinds kind)]
    (api/check-404 (http-request.db/stored-row model id))
    (delete! [id])
    api/generic-204-no-content))

(def routes
  "`/api/ee/http-request` routes."
  (api.macros/ns-handler *ns* +auth))
