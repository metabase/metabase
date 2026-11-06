(ns metabase.cache.api
  (:require
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.cache.db :as cache.db]
   [metabase.cache.models.cache-config :as cache-config]
   [metabase.config.core :as config]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.models.interface :as mi]
   [metabase.premium-features.core :as premium-features]
   [metabase.request.core :as request]
   [metabase.util.cron :as u.cron]
   [metabase.util.i18n :refer [deferred-tru tru trun]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.recognitum :as u.rec]
   [recognitum.core :as rec]
   [toucan2.core :as t2]))

;; Data shape

;;; TODO (Cam 10/3/25) -- move these schemas into a `.schemas` namespace to follow module shape guidelines

(defn- cache-strategy-dispatch
  "`:multi` dispatch for a cache strategy.

  `:type` arrives from JSON as a string, and `:multi` dispatches before the branch that would coerce it to a keyword
  runs, so the dispatch has to do the coercion itself. A sibling `[:map [:type [:enum ...]]]` guard can't do it for
  us: request decoding would then strip every key the guard doesn't name, emptying out the strategy."
  [strategy]
  (let [strategy-type (:type strategy)]
    (when (or (keyword? strategy-type) (string? strategy-type))
      (keyword strategy-type))))

(mr/def ::cache-strategy.nocache
  ::lib.schema/cache-strategy.nocache)

(mr/def ::cache-strategy.ttl
  "[[::lib.schema/cache-strategy.ttl]] as it may be configured: whole numbers."
  [:merge
   ::lib.schema/cache-strategy.ttl
   [:map {:closed true}
    [:multiplier      ms/PositiveInt]
    [:min_duration_ms ms/IntGreaterThanOrEqualToZero]]])

(mr/def ::cache-strategy.oss
  "Schema for a caching strategy (OSS)"
  [:multi {:description      (deferred-tru "cache strategy :type must be one of :nocache, :ttl")
           :decode/normalize lib.schema.common/normalize-map-no-kebab-case
           :dispatch         cache-strategy-dispatch
           :error/fn    (fn [{:keys [value]} _]
                          (tru "invalid cache strategy :type {0}, must be one of :nocache, :ttl"
                               (pr-str (:type value))))}
   [:nocache ::cache-strategy.nocache]
   [:ttl     ::cache-strategy.ttl]])

(mr/def ::cache-strategy.ee.duration
  "[[::lib.schema/cache-strategy.duration]] as it may be configured: a whole number of units."
  [:merge
   ::lib.schema/cache-strategy.duration
   [:map {:closed true}
    [:duration ms/PositiveInt]]])

(mr/def ::cache-strategy.ee.schedule
  "[[::lib.schema/cache-strategy.schedule]] as it may be configured: a valid cron schedule."
  [:merge
   ::lib.schema/cache-strategy.schedule
   [:map {:closed true}
    [:schedule u.cron/CronScheduleString]]])

;;; This is basically the same schema as `:metabase-enterprise.cache.strategies/cache-strategy` except it doesn't have
;;; the optional `:invalidated-at` keys
(mr/def ::cache-strategy.ee
  "Schema for a caching strategy in EE when we have an premium token with `:cache-granular-controls`."
  [:multi {:description      (deferred-tru "cache strategy :type must be one of :nocache, :ttl, :duration, :schedule")
           :decode/normalize lib.schema.common/normalize-map-no-kebab-case
           :dispatch         cache-strategy-dispatch
           :error/fn    (fn [{:keys [value]} _]
                          (tru "invalid cache strategy :type {0}, must be one of :nocache, :ttl, :duration, :schedule"
                               (pr-str (:type value))))}
   [:nocache     ::cache-strategy.nocache]
   [:ttl         ::cache-strategy.ttl]
   [:duration    ::cache-strategy.ee.duration]
   [:schedule    ::cache-strategy.ee.schedule]])

(mr/def ::cache-strategy
  (if config/ee-available?
    [:multi
     {:dispatch (fn [_value]
                  (if (premium-features/has-feature? :cache-granular-controls)
                    :ee
                    :oss))}
     [:ee  ::cache-strategy.ee]
     [:oss ::cache-strategy.oss]]
    ::cache-strategy.oss))

(rec/defproven CacheSchedule
               [schedule]
  u.cron/schedule
  (crons [] [schedule]))

(defn- check-schedule!
  "Throw a 400 when `strategy` is a schedule strategy whose cron never fires or fires more than once a minute."
  [{:keys [schedule] :as strategy}]
  (when (= :schedule (keyword (:type strategy)))
    (u.rec/seal! (assoc (rec/draft CacheSchedule) ::schedule schedule) u.cron/schedule-messages)))

(defn- assert-valid-models [model ids premium?]
  (cond
    (= model "root")
    (when-not (some zero? ids)
      (throw (ex-info (tru "Root configuration is only valid with model_id = 0") {:status-code 404
                                                                                  :model_id    (first ids)})))

    (not premium?)
    (throw (premium-features/ee-feature-error (tru "Granular Caching")))

    :else
    (api/check-404 (case model
                     "database"  (cache.db/database-with-ids ids)
                     "dashboard" (cache.db/dashboard-with-ids ids)
                     "question"  (cache.db/card-with-ids ids)))))

(mr/def ::cache-config-item
  [:map
   [:model    cache-config/CachingModel]
   [:model_id ms/IntGreaterThanOrEqualToZero]
   [:strategy [:map [:type :keyword]]]
   [:name       {:optional true} [:maybe :string]]
   [:collection {:optional true} [:maybe [:map
                                          [:id   ms/PositiveInt]
                                          [:name [:maybe :string]]
                                          [:authority_level {:optional true} [:maybe :string]]
                                          [:type {:optional true} [:maybe :string]]]]]])

(mr/def ::cache-config-list-response
  [:map
   [:data  [:sequential ::cache-config-item]]
   [:total {:optional true} ms/IntGreaterThanOrEqualToZero]
   [:limit  {:optional true} [:maybe ms/PositiveInt]]
   [:offset {:optional true} [:maybe ms/IntGreaterThanOrEqualToZero]]])

(mr/def ::cache-config-store-response
  [:map [:id ms/PositiveInt]])

(mr/def ::cache-invalidate-response
  [:map
   [:status [:= 200]]
   [:body   [:map
             [:count   :int]
             [:message :string]]]])

(defn- check-cache-access [model id]
  (if (or (nil? id)
          ;; sometimes its a sequence and we're going to check for settings access anyway
          (not (number? id))
          (zero? id))
    ;; if you're not accessing a concrete entity, you have to be an admin
    (api/check-superuser)
    ;; Use CacheConfig's can-write? which checks collection permissions directly,
    ;; bypassing the remote-sync content lock on Dashboards/Cards.
    (api/check-403 (mi/can-write? (t2/instance :model/CacheConfig {:model model :model_id id})))))

(api.macros/defendpoint :get "/" :- ::cache-config-list-response
  "Return cache configuration. Supports pagination via `limit` and `offset` query parameters,
   and sorting via `sort_column` and `sort_direction`."
  [_route-params
   {:keys [model collection id] :as params}
   :- [:merge
       [:map {:closed true}
        [:model      {:default ["root"]} (mu/with (ms/QueryVectorOf cache-config/CachingModel)
                                                  {:description "Type of model"})]
        [:collection {:optional true} (mu/with [:maybe ms/PositiveInt]
                                               {:description "Collection id to filter results. Returns everything if not supplied."})]
        [:id         {:optional true} (mu/with [:maybe ms/PositiveInt]
                                               {:description "Model id to get configuration for."})]]
       cache-config/SortParams]]
  (when (and (not (premium-features/enable-cache-granular-controls?))
             (not= model ["root"]))
    (throw (premium-features/ee-feature-error (tru "Granular Caching"))))
  (check-cache-access (first model) id)
  (let [sort-params (select-keys params [:sort_column :sort_direction])
        limit       (request/limit)
        offset      (request/offset)
        data        (cache-config/get-list model collection id limit offset sort-params)]
    (if limit
      {:data   data
       :total  (cache-config/get-list-total model collection id)
       :limit  limit
       :offset offset}
      {:data data})))

(api.macros/defendpoint :put "/" :- ::cache-config-store-response
  "Store cache configuration."
  [_route-params
   _query-params
   {:keys [model model_id] :as config} :- [:map {:closed true}
                                           [:model    cache-config/CachingModel]
                                           [:model_id ms/IntGreaterThanOrEqualToZero]
                                           [:strategy ::cache-strategy]]]
  (assert-valid-models model [model_id] (premium-features/enable-cache-granular-controls?))
  (check-cache-access model model_id)
  (check-schedule! (:strategy config))
  {:id (cache-config/store! api/*current-user-id* config)})

(api.macros/defendpoint :delete "/" :- :nil
  "Delete cache configurations."
  [_route-params
   _query-params
   {:keys [model model_id]} :- [:map {:closed true}
                                [:model    cache-config/CachingModel]
                                [:model_id (ms/QueryVectorOf ms/IntGreaterThanOrEqualToZero)]]]
  (assert-valid-models model model_id (premium-features/enable-cache-granular-controls?))
  (doseq [id model_id] (check-cache-access model id))
  (cache-config/delete! api/*current-user-id* model model_id)
  nil)

(api.macros/defendpoint :post "/invalidate" :- ::cache-invalidate-response
  "Invalidate cache entries.

  Use it like `/api/cache/invalidate?database=1&dashboard=15` (any number of database/dashboard/question can be
  supplied).

  `&include=overrides` controls whenever you want to invalidate cache for a specific cache configuration without
  touching all nested configurations, or you want your invalidation to trickle down to every card."
  [_route-params
   {:keys [include database dashboard question]}
   :- [:map {:closed true}
       [:include   {:optional true} [:maybe {:description "All cache configuration overrides should invalidate cache too"}
                                     [:= :overrides]]]
       [:database  {:optional true} [:maybe {:description "A list of database ids"}
                                     (ms/QueryVectorOf ms/IntGreaterThanOrEqualToZero)]]
       [:dashboard {:optional true} [:maybe {:description "A list of dashboard ids"}
                                     (ms/QueryVectorOf ms/IntGreaterThanOrEqualToZero)]]
       [:question  {:optional true} [:maybe {:description "A list of question ids"}
                                     (ms/QueryVectorOf ms/IntGreaterThanOrEqualToZero)]]]]
  (when-not (premium-features/enable-cache-granular-controls?)
    (throw (premium-features/ee-feature-error (tru "Granular Caching"))))
  ;; Require at least one target. Without a filter there is nothing to invalidate, so the request is
  ;; malformed rather than not-found: returning 404 here misled callers into thinking the endpoint
  ;; itself did not exist (see #66499), and a 200 would falsely imply something was invalidated.
  (when (every? empty? [database dashboard question])
    (throw (ex-info (tru "At least one of `database`, `dashboard`, or `question` is required.")
                    {:status-code 400})))
  (doseq [db-id database] (api/write-check :model/Database db-id))
  (doseq [dashboard-id dashboard] (api/write-check :model/Dashboard dashboard-id))
  (doseq [question-id question] (api/write-check :model/Card question-id))
  (let [cnt (cache-config/invalidate! {:databases       database
                                       :dashboards      dashboard
                                       :questions       question
                                       :with-overrides? (= include :overrides)})]
    ;; A well-formed filter that simply matched no cached results is a successful no-op (200); the
    ;; `:message` below explains what happened.
    {:status 200
     :body   {:count   cnt
              ;; Use condp instead of case to avoid Clojure compiler warnings.
              :message (condp = [(= include :overrides) (if (pos? cnt) 1 cnt)]
                         [true -1]  (tru "Could not find any questions for the criteria you specified.")
                         [true 0]   (tru "No cached results to clear.")
                         [true 1]   (trun "Cleared a cached result." "Cleared {0} cached results." cnt)
                         [false -1] (tru "Nothing to invalidate.")
                         [false 0]  (tru "No cache configuration to invalidate.")
                         [false 1]  (trun "Invalidated cache configuration." "Invalidated {0} cache configurations." cnt))}}))
