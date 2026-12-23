(ns ^{:instrument/args true} metabase-enterprise.http-request.db
  "Application database queries for the http-request module."
  (:require
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase.app-db.core :as mdb]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(def ^:private Model
  [:enum :model/HttpRequestSecret :model/HttpRequestVariable])

(mu/defn value-ids-by-service :- [:map-of ms/NanoIdString [:set ms/PositiveInt]]
  "The ids of the rows of `model` of each of the services with `entity-ids`, by its entity id, with no entry for a
  service without any."
  [model      :- Model
   entity-ids :- [:sequential ms/NanoIdString]]
  (-> (group-by :service_entity_id
                (mdb/select-batched #(t2/select [model :id :service_entity_id] :service_entity_id [:in %]) entity-ids))
      (update-vals #(into #{} (map :id) %))))

(mu/defn synced-service-items :- [:sequential ::http-request.schema/service.synced-item]
  "The services with `ids`, as remote sync lists them."
  [ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/select [:model/HttpService :id :name] :id [:in %]) ids))

(mu/defn service-rows-named-ignoring-case :- [:sequential [:map {:closed true}
                                                           [:id                ms/PositiveInt]
                                                           [:name              :string]
                                                           [:service_entity_id ms/NanoIdString]]]
  "The id, name and service of each row of `model` whose lower-cased name is one of `lower-names`, in any service."
  [model       :- Model
   lower-names :- [:sequential :string]]
  (mdb/select-batched #(t2/select [model :id :name :service_entity_id] {:where [:in [:lower :name] %]}) lower-names))

(mu/defn services-with-entity-ids :- [:sequential ::http-request.schema/service]
  "The services of the worktree this thread works in whose entity id is one of `entity-ids`."
  [entity-ids :- [:sequential ms/NanoIdString]]
  (mdb/select-batched #(t2/select :model/HttpService :entity_id [:in %]) entity-ids))

(mu/defn entity-ids-of-any-worktree :- [:set ms/NanoIdString]
  "Those of `entity-ids` that a service of any worktree has."
  [entity-ids :- [:sequential ms/NanoIdString]]
  (mdb/with-all-worktrees-scope
    (into #{} (map :entity_id) (mdb/select-batched #(t2/select [:model/HttpService :entity_id] :entity_id [:in %])
                                                   entity-ids))))
