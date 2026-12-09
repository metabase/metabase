(ns metabase-enterprise.http-request.db
  "Application database queries for the http-request module."
  (:require
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase.app-db.core :as mdb]
   [metabase.remote-sync.schema :as remote-sync.schema]
   [metabase.users.schema]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(def ^:private Model
  [:enum :model/HttpRequestSecret :model/HttpRequestVariable])

(def ^:private StoredRow
  [:or ::http-request.schema/secret ::http-request.schema/variable])

(mu/defn stored-rows :- [:sequential StoredRow]
  "The rows of `model` of the services with `entity-ids`, a secret without its value, in name order within each
  service."
  [model      :- Model
   entity-ids :- [:sequential ms/NanoIdString]]
  (mdb/select-batched #(t2/select model :service_entity_id [:in %] {:order-by [[:name :asc]]}) entity-ids))

(mu/defn stored-row :- [:maybe StoredRow]
  "The row of `model` with `id` of the service with `entity-id`, a secret without its value, or nil."
  [model     :- Model
   entity-id :- ms/NanoIdString
   id        :- ms/PositiveInt]
  (t2/select-one model :id id :service_entity_id entity-id))

(mu/defn value-ids-by-service :- [:map-of ms/NanoIdString [:set ms/PositiveInt]]
  "The ids of the rows of `model` of each of the services with `entity-ids`, by its entity id, with no entry for a
  service without any."
  [model      :- Model
   entity-ids :- [:sequential ms/NanoIdString]]
  (-> (group-by :service_entity_id
                (mdb/select-batched #(t2/select [model :id :service_entity_id] :service_entity_id [:in %]) entity-ids))
      (update-vals #(into #{} (map :id) %))))

(mu/defn services :- [:sequential ::http-request.schema/service]
  "Every service of the worktree this thread works in, in name order."
  []
  (t2/select :model/HttpService {:order-by [[:name :asc]]}))

(mu/defn builtin-services :- [:sequential ::http-request.schema/service]
  "The built-in services of the worktree this thread works in."
  []
  (t2/select :model/HttpService :builtin [:not= nil]))

(mu/defn custom-service-names-ignoring-case :- [:set :string]
  "Those of `lower-names` that a service of the worktree this thread works in that isn't built in has as its name, both
  lower-cased."
  [lower-names :- [:sequential :string]]
  (into #{}
        (map (comp u/lower-case-en :name))
        (mdb/select-batched #(t2/select [:model/HttpService :name] {:where [:and [:in [:lower :name] %] [:= :builtin nil]]})
                            lower-names)))

(mu/defn synced-services-clause :- [:fn vector?]
  "The clause over the HttpService table aliased `alias` selecting the services remote sync syncs, all but the built-in
  ones."
  [alias :- :keyword
   _opts :- ::remote-sync.schema/synced-filter-opts]
  [:= (u/qualified-key alias :builtin) nil])

(mu/defn builtin-services-clause :- [:fn vector?]
  "The clause over the HttpService table aliased `alias` selecting the built-in services every instance has."
  [alias :- :keyword]
  [:not= (u/qualified-key alias :builtin) nil])

(mu/defn synced-service-items :- [:sequential ::http-request.schema/service.synced-item]
  "The services with `ids`, as remote sync lists them."
  [ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/select [:model/HttpService :id :name] :id [:in %]) ids))

(mu/defn service :- [:maybe ::http-request.schema/service]
  "The service with `id` of the worktree this thread works in, or nil."
  [id :- ms/PositiveInt]
  (t2/select-one :model/HttpService :id id))

(mu/defn named-ignoring-case :- [:sequential [:map {:closed true} [:id ms/PositiveInt] [:name :string]]]
  "The id and name of each service of the worktree this thread works in whose lower-cased name is one of
  `lower-names`."
  [lower-names :- [:sequential :string]]
  (mdb/select-batched #(t2/select [:model/HttpService :id :name] {:where [:in [:lower :name] %]}) lower-names))

(mu/defn service-rows-named-ignoring-case :- [:sequential [:map {:closed true}
                                                           [:id                ms/PositiveInt]
                                                           [:name              :string]
                                                           [:service_entity_id ms/NanoIdString]]]
  "The id, name and service of each row of `model` whose lower-cased name is one of `lower-names`, in any service."
  [model       :- Model
   lower-names :- [:sequential :string]]
  (mdb/select-batched #(t2/select [model :id :name :service_entity_id] {:where [:in [:lower :name] %]}) lower-names))

(mu/defn service-rows-named :- [:sequential [:map
                                             [:id                ms/PositiveInt]
                                             [:name              :string]
                                             [:service_entity_id ms/NanoIdString]]]
  "Each row of `model` of a service with one of `entity-ids` named one of `names` that has a value, as the app DB
  compares names: on MySQL, ignoring case. With `values?`, with its value and a secret's allowed hosts."
  [model             :- Model
   entity-ids        :- [:sequential ms/NanoIdString]
   names             :- [:sequential :string]
   {:keys [values?]} :- [:map [:values? {:optional true} :boolean]]]
  (let [columns (cond-> [model :id :name :service_entity_id]
                  values?                                         (conj :value)
                  (and values? (= model :model/HttpRequestSecret)) (conj :allowed_hosts))]
    (mdb/select-batched #(t2/select columns {:where [:and
                                                     [:in :service_entity_id entity-ids]
                                                     [:in :name %]
                                                     [:not= :value nil]]})
                        names)))

(mu/defn unset-ids :- [:set ms/PositiveInt]
  "Those of `ids`, rows of `model`, that have no value."
  [model :- Model
   ids   :- [:sequential ms/PositiveInt]]
  (into #{} (mdb/select-batched #(t2/select-pks-vec model :id [:in %] :value nil) ids)))

(mu/defn unset-rows-named :- [:sequential [:map {:closed true}
                                           [:id                ms/PositiveInt]
                                           [:name              :string]
                                           [:service_entity_id ms/NanoIdString]]]
  "Each row of `model` of a service with one of `entity-ids` named one of `names` that has no value, as the app DB
  compares names: on MySQL, ignoring case."
  [model      :- Model
   entity-ids :- [:sequential ms/NanoIdString]
   names      :- [:sequential :string]]
  (mdb/select-batched #(t2/select [model :id :name :service_entity_id]
                                  :service_entity_id [:in entity-ids] :name [:in %] :value nil)
                      names))

(mu/defn rows-with-ids :- [:sequential StoredRow]
  "The rows of `model` with `ids`, a secret without its value."
  [model :- Model
   ids   :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/select model :id [:in %]) ids))

(mu/defn dependency-items :- [:maybe :map]
  "The query of the rows of `model` the dependencies lists hold for `opts`, as `entity_id`, `name` and `location`: all
  of them for a superuser, none for anyone else."
  [model                   :- [:enum :model/HttpRequestSecret :model/HttpRequestVariable :model/HttpService]
   {:keys [is-superuser?]} :- :metabase.dependencies.items/items-opts]
  (when is-superuser?
    (let [column #(u/qualified-key (t2/table-name model) %)]
      {:select [[(column :id) :entity_id] [(column :name) :name] [nil :location]]
       :from   [(t2/table-name model)]})))

(mu/defn hydrate-creators :- [:sequential [:map [:creator {:optional true} [:maybe :metabase.users.schema/user]]]]
  "`rows`, HttpRequestSecrets or HttpRequestVariables, each with the User who created it as `:creator`, read for all of them
  at once."
  [rows :- [:sequential [:or ::http-request.schema/secret ::http-request.schema/variable]]]
  (t2/hydrate rows :creator))

(mu/defn hydrate-services :- [:sequential [:map [:can_write :boolean]]]
  "`services`, each with `:can_write`, which is false."
  [services :- [:sequential ::http-request.schema/service]]
  (t2/hydrate services :can_write))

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

(mu/defn ids-without-service :- [:sequential ms/PositiveInt]
  "The ids of the rows of `model` whose service no worktree has."
  [model :- Model]
  (mdb/with-all-worktrees-scope
    (mapv :id (t2/select [model :id] {:where [:not-in :service_entity_id
                                              ^:allow-subquery {:select [:entity_id]
                                                                :from   [(t2/table-name :model/HttpService)]}]}))))

(mu/defn ids-of-services :- [:sequential ms/PositiveInt]
  "The ids of the rows of `model` that belong to a service whose entity id is one of `entity-ids`."
  [model      :- Model
   entity-ids :- [:sequential ms/NanoIdString]]
  (mapv :id (mdb/select-batched #(t2/select [model :id] :service_entity_id [:in %]) entity-ids)))
