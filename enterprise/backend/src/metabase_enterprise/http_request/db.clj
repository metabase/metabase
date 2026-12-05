(ns metabase-enterprise.http-request.db
  "Application database queries for the http-request module."
  (:require
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase.app-db.core :as mdb]
   [metabase.users.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(def ^:private Model
  [:enum :model/HttpRequestSecret :model/HttpRequestEnv])

(def ^:private StoredRow
  [:or ::http-request.schema/secret ::http-request.schema/env])

(mu/defn stored-rows :- [:sequential StoredRow]
  "Every row of `model`, a secret without its value, in name order."
  [model :- Model]
  (t2/select model {:order-by [[:name :asc]]}))

(mu/defn stored-row :- [:maybe StoredRow]
  "The row of `model` with `id`, a secret without its value, or nil."
  [model :- Model
   id    :- ms/PositiveInt]
  (t2/select-one model :id id))

(mu/defn stored-names :- [:sequential :string]
  "The name of each row of `model` named one of `names`, as the app DB compares names: on MySQL, ignoring case."
  [model :- Model
   names :- [:sequential :string]]
  (mdb/select-batched #(t2/select-fn-vec :name [model :name] :name [:in %]) names))

(mu/defn named-ignoring-case :- [:sequential [:map {:closed true} [:id ms/PositiveInt] [:name :string]]]
  "The id and name of each row of `model` whose lower-cased name is one of `lower-names`."
  [model       :- Model
   lower-names :- [:sequential :string]]
  (mdb/select-batched #(t2/select [model :id :name] {:where [:in [:lower :name] %]}) lower-names))

(mu/defn secrets-with-values :- [:sequential [:map {:closed true} [:name :string] [:value :string] [:allowed_hosts [:sequential :string]]]]
  "The name, value and allowed hosts of each HttpRequestSecret named one of `names`, as the app DB compares names: on
  MySQL, ignoring case."
  [names :- [:sequential :string]]
  (mdb/select-batched #(t2/select [:model/HttpRequestSecret :name :value :allowed_hosts] :name [:in %]) names))

(mu/defn envs-with-values :- [:sequential [:map {:closed true} [:name :string] [:value :string]]]
  "The name and value of each HttpRequestEnv named one of `names`, as the app DB compares names: on MySQL, ignoring
  case."
  [names :- [:sequential :string]]
  (mdb/select-batched #(t2/select [:model/HttpRequestEnv :name :value] :name [:in %]) names))

(mu/defn hydrate-creators :- [:sequential [:map [:creator {:optional true} [:maybe :metabase.users.schema/user]]]]
  "`rows`, HttpRequestSecrets or HttpRequestEnvs, each with the User who created it as `:creator`, read for all of them
  at once."
  [rows :- [:sequential [:or ::http-request.schema/secret ::http-request.schema/env]]]
  (t2/hydrate rows :creator))

(mu/defn user-tenant-id :- [:maybe ms/PositiveInt]
  "The id of the Tenant of the User with `user-id`, or nil."
  [user-id :- ms/PositiveInt]
  (t2/select-one-fn :tenant_id :model/User :id user-id))
