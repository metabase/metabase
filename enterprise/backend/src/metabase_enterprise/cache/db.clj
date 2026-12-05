(ns metabase-enterprise.cache.db
  "Application database queries for the cache module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for hydration."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(def ^:private DurationScope
  "One `{:model :model-id :rerun-cutoff}` scope, as built by `duration-scopes`."
  [:map {:closed true}
   [:model         :string]
   [:model-id      ms/PositiveInt]
   [:rerun-cutoff  ms/TemporalInstant]])

(def ^:private view-contexts
  "Contexts of runs that show a Card to someone viewing it or its Dashboard, the runs whose cache entries automatic
  refresh keeps warm."
  ["question" "dashboard" "public-question" "public-dashboard" "embedded-question" "embedded-dashboard"])

(mu/defn card-cache-config
  "The most specific CacheConfig applying to the Card with `card-id` on the Dashboard with `dashboard-id` in the
  Database with `database-id`, or nil."
  [card-id      :- ::lib.schema.id/card
   dashboard-id :- [:maybe ::lib.schema.id/dashboard]
   database-id  :- [:maybe ::lib.schema.id/database]]
  (let [qs (for [[i model model-id] [[1 "question"  card-id]
                                     [2 "dashboard" dashboard-id]
                                     [3 "database"  database-id]
                                     [4 "root"      0]]
                 :when              model-id]
             ^:allow-subquery
             {:from   [(t2/table-name :model/CacheConfig)]
              :select [:id
                       [[:inline i] :ordering]]
              :where  [:and
                       [:= :model model]
                       [:= :model_id model-id]]})]
    (t2/select-one :model/CacheConfig
                   :id ^:allow-subquery {:from     [[^:allow-subquery {:union-all qs} :unused_alias]]
                                         :select   [:id]
                                         :order-by :ordering
                                         :limit    [:inline 1]})))

(mu/defn cards-by-id
  "A map of ID to Card for `card-ids`."
  [card-ids :- [:set ::lib.schema.id/card]]
  (mdb/select-batched-map #(t2/select-pk->fn identity :model/Card :id [:in %]) card-ids))

(mu/defn router-database-ids
  "The subset of `database-ids` that are database routers."
  [database-ids :- [:set ::lib.schema.id/database]]
  (mdb/select-batched-set #(t2/select-fn-set :database_id :model/DatabaseRouter :database_id [:in %]) database-ids))

(mu/defn duration-cache-configs
  "The duration CacheConfigs that refresh automatically."
  []
  (t2/select :model/CacheConfig :strategy :duration :refresh_automatically true))

(mu/defn- card-on-dashboard-where-clause :- vector?
  "Where-clause for the Card in `card-id-column` being on the Dashboard in `dashboard-id-column`, as a dashcard's
  Card or one of its series."
  [card-id-column      :- :keyword
   dashboard-id-column :- :keyword]
  [:exists ^:allow-subquery {:select    [[[:inline 1]]]
                             :from      [[(t2/table-name :model/DashboardCard) :dc]]
                             :left-join [[(t2/table-name :model/DashboardCardSeries) :dcs]
                                         [:= :dcs.dashboardcard_id :dc.id]]
                             :where     [:and
                                         [:= :dc.dashboard_id dashboard-id-column]
                                         [:or [:= :dc.card_id card-id-column] [:= :dcs.card_id card-id-column]]]}])

(mu/defn duration-queries-to-rerun
  "The query definitions to rerun for the duration cache `scopes`, each `{:model :model-id :rerun-cutoff}`, counting
  only executions in `view-contexts` started after `started-after`; `parameterized?` selects parameterized or plain
  queries."
  [scopes         :- [:sequential DurationScope]
   started-after  :- ms/TemporalInstant
   parameterized? :- :boolean]
  (into []
        (distinct)
        (mdb/select-batched
         (fn [scopes]
           (t2/select
            :model/Query
            {:select [:u.query :u.cache-hash :u.card-id :u.dashboard-id :u.count]
             :from   [[^:allow-subquery
                       {:union (for [{:keys [model model-id rerun-cutoff]} scopes]
                                 ^:allow-subquery
                                 {:nest
                                  ^:allow-subquery
                                  {:select   [[:q.query :query]
                                              [:qc.query_hash :cache-hash]
                                              [:qe.card_id :card-id]
                                              [:qe.dashboard_id :dashboard-id]
                                              [[:count :q.query_hash] :count]]
                                   :from     [[(t2/table-name :model/Query) :q]]
                                   :join     [[(t2/table-name :model/QueryExecution) :qe] [:= :qe.hash :q.query_hash]
                                              [(t2/table-name :model/QueryCache) :qc] [:= :qc.query_hash :qe.cache_hash]]
                                   :where    [:and
                                              (case model
                                                "question"  [:= :qe.card_id model-id]
                                                "dashboard" [:and
                                                             [:= :qe.dashboard_id model-id]
                                                             (card-on-dashboard-where-clause :qe.card_id :qe.dashboard_id)])
                                              [:<= :qc.updated_at rerun-cutoff]
                                              [:>= :qe.started_at started-after]
                                              [:= :qe.error nil]
                                              [:= :qe.is_sandboxed false]
                                              [:in :qe.context view-contexts]
                                              (if parameterized?
                                                [:and
                                                 [:= :qe.parameterized true]
                                                 ;; Only rerun a parameterized query if it's had a cache hit within
                                                 ;; the last caching window
                                                 [:= :qe.cache_hit true]]
                                                [:= :qe.parameterized false])]
                                   :group-by [:q.query_hash :q.query :qc.query_hash :qe.card_id :qe.dashboard_id]}})}
                       :u]]}))
         scopes)))

(mu/defn scheduled-base-query-to-rerun
  "The unparameterized query definition of the Card with `card-id` that a run in `view-contexts` or a cache refresh
  executed most recently after `started-after`, or nil."
  [card-id       :- ::lib.schema.id/card
   started-after :- ms/TemporalInstant]
  (t2/select-one :model/Query
                 {:select   [:q.query [:qe.card_id :card-id]]
                  :from     [[(t2/table-name :model/Query) :q]]
                  :join     [[(t2/table-name :model/QueryExecution) :qe] [:= :qe.hash :q.query_hash]]
                  :where    [:and
                             [:= :qe.card_id card-id]
                             [:= :qe.parameterized false]
                             [:= :qe.error nil]
                             [:= :qe.is_sandboxed false]
                             [:in :qe.context (conj view-contexts "cache-refresh")]
                             [:>= :qe.started_at started-after]]
                  :order-by [[:qe.started_at :desc]]
                  :limit    1}))

(mu/defn scheduled-parameterized-queries-to-rerun
  "The `limit` most common parameterized query definitions of the Card with `card-id` that runs in `view-contexts`
  executed after `rerun-cutoff`."
  [card-id      :- ::lib.schema.id/card
   rerun-cutoff :- ms/TemporalInstant
   limit        :- ms/PositiveInt]
  (t2/select :model/Query
             {:select   [:q.query [:qe.card_id :card-id]]
              :from     [[(t2/table-name :model/Query) :q]]
              :join     [[(t2/table-name :model/QueryExecution) :qe] [:= :qe.hash :q.query_hash]]
              :where    [:and
                         [:= :qe.card_id card-id]
                         [:>= :qe.started_at rerun-cutoff]
                         [:in :qe.context view-contexts]
                         [:= :parameterized true]
                         [:= :qe.error nil]
                         [:= :qe.is_sandboxed false]]
              :group-by [:q.query_hash :q.query :qe.card_id]
              :order-by [[[:count :q.query_hash] :desc]
                         [[:min :qe.started_at] :asc]]
              :limit    limit}))

(mu/defn dashboard
  "The Dashboard with `dashboard-id`, or nil."
  [dashboard-id :- ::lib.schema.id/dashboard]
  (t2/select-one :model/Dashboard :id dashboard-id))

(mu/defn cache-configs-ready-to-run
  "The CacheConfigs of `strategy` whose next run is unset or due at `now`."
  [strategy :- :keyword
   now      :- ms/TemporalInstant]
  (t2/select :model/CacheConfig
             :strategy strategy
             {:where [:or
                      [:= :next_run_at nil]
                      [:<= :next_run_at now]]}))
