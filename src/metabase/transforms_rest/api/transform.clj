(ns metabase.transforms-rest.api.transform
  (:require
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.api.util.handlers :as handlers]
   [metabase.eid-translation.core :as eid-translation]
   [metabase.request.core :as request]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms-rest.api.transform-dag-run :as transforms.dag-run]
   [metabase.transforms-rest.api.transform-job]
   [metabase.transforms-rest.api.transform-tag]
   [metabase.transforms-rest.api.util :as transforms-rest.api.u]
   [metabase.transforms-rest.db :as transforms-rest.db]
   [metabase.transforms-rest.schema :as transforms-rest.schema]
   [metabase.transforms.core :as transforms.core]
   [metabase.transforms.models.transform :as transform]
   [metabase.transforms.models.transform-run-cancelation :as transform-run-cancelation]
   [metabase.transforms.schema :as transforms.schema]
   [metabase.transforms.util :as transforms.u]
   [metabase.util :as u]
   [metabase.util.i18n :refer [deferred-tru LocalizedString]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2])
  (:import
   (java.time OffsetDateTime)))

(comment metabase.transforms-rest.api.transform-job/keep-me
         metabase.transforms-rest.api.transform-tag/keep-me)

(set! *warn-on-reflection* true)

(mr/def ::transform-source ::transforms.schema/transform-source)

(mr/def ::transform-target ::transforms.schema/transform-target)

(def ^:private CreatorResponse
  [:map {:closed true}
   [:id pos-int?]
   [:email :string]
   [:first_name [:maybe :string]]
   [:last_name [:maybe :string]]
   [:common_name {:optional true} [:maybe :string]]
   [:last_login {:optional true} [:maybe :any]]
   [:is_qbnewb {:optional true} :boolean]
   [:is_superuser {:optional true} :boolean]
   [:is_data_analyst {:optional true} :boolean]
   [:tenant_id {:optional true} [:maybe :any]]
   [:date_joined {:optional true} :any]])

(def ^:private OwnerResponse
  [:map {:closed true}
   [:id {:optional true} pos-int?]
   [:email :string]
   [:first_name {:optional true} [:maybe :string]]
   [:last_name {:optional true} [:maybe :string]]
   [:common_name {:optional true} [:maybe :string]]])

(def ^:private TransformLastRunResponse
  [:map {:closed true}
   [:id pos-int?]
   [:transform_id pos-int?]
   [:run_method :keyword]
   [:status [:enum :started :succeeded :failed :timeout :canceled :canceling]]
   [:is_active [:maybe :boolean]]
   [:start_time :any]
   [:end_time {:optional true} [:maybe :any]]
   [:message [:maybe :string]]
   [:user_id [:maybe pos-int?]]
   [:transform_name {:optional true} [:maybe :string]]
   [:transform_entity_id {:optional true} [:maybe ms/NanoIdString]]
   [:job_run_id {:optional true} [:maybe pos-int?]]
   [:dag_run_id {:optional true} [:maybe pos-int?]]
   [:checkpoint_filter_field_id {:optional true} [:maybe pos-int?]]
   [:checkpoint_lo_value {:optional true} [:maybe :string]]
   [:checkpoint_hi_value {:optional true} [:maybe :string]]
   [:metered_as {:optional true} [:maybe :string]]])

(def ^:private TransformResponse
  [:map {:closed true}
   [:id pos-int?]
   [:name :string]
   [:description [:maybe :string]]
   [:source :any]
   [:target :any]
   [:table_dependencies {:optional true} [:maybe [:sequential :map]]]
   [:source_type :keyword]
   [:source_database_id {:optional true} [:maybe pos-int?]]
   [:source_readable {:optional true} [:maybe :boolean]]
   [:entity_id [:maybe ms/NanoIdString]]
   [:created_at :any]
   [:updated_at :any]
   [:creator_id pos-int?]
   [:collection_id [:maybe pos-int?]]
   [:target_db_id {:optional true} [:maybe pos-int?]]
   [:run_trigger {:optional true} [:maybe :keyword]]
   [:creator CreatorResponse]
   [:last_run {:optional true} [:maybe TransformLastRunResponse]]
   [:tag_ids {:optional true} [:sequential pos-int?]]
   [:table {:optional true} [:maybe :map]]
   [:target_table_id {:optional true} [:maybe pos-int?]]
   [:owner_user_id {:optional true} [:maybe pos-int?]]
   [:owner_email {:optional true} [:maybe :string]]
   [:owner {:optional true} [:maybe OwnerResponse]]
   [:last_checkpoint_value {:optional true} [:maybe :string]]
   [:can_read {:optional true} :boolean]
   [:can_write {:optional true} :boolean]
   [:can_run {:optional true} :boolean]
   ;; The table that a run writes in place of `target`, when that has a table remapping. Set only by GET /:id.
   [:target_replacement {:optional true} [:maybe [:map {:closed true}
                                                  [:schema [:maybe :string]]
                                                  [:name :string]]]]
   ;; Index methods requestable on the target table (driver capability); nil when unsupported. Set only by GET /:id.
   ;; Referenced by registry keyword (not a require) to avoid a transforms-rest -> driver module dependency; the schema
   ;; is registered by `metabase.driver`, which is loaded well before any response is coerced.
   [:requestable_indexes {:optional true} [:maybe :metabase.driver/supported-index-methods]]])

(def ^:private TransformRunResponse
  [:map {:closed true}
   [:id pos-int?]
   [:transform_id [:maybe pos-int?]]
   [:run_method :keyword]
   [:status [:enum :started :succeeded :failed :timeout :canceled :canceling]]
   [:is_active [:maybe :boolean]]
   [:start_time :any]
   [:end_time {:optional true} [:maybe :any]]
   [:message [:maybe :string]]
   [:user_id [:maybe pos-int?]]
   [:transform_name {:optional true} [:maybe :string]]
   [:transform_entity_id {:optional true} [:maybe ms/NanoIdString]]
   [:job_run_id {:optional true} [:maybe pos-int?]]
   [:dag_run_id {:optional true} [:maybe pos-int?]]
   [:checkpoint_filter_field_id {:optional true} [:maybe pos-int?]]
   [:checkpoint_lo_value {:optional true} [:maybe :string]]
   [:checkpoint_hi_value {:optional true} [:maybe :string]]
   [:metered_as {:optional true} [:maybe :string]]
   ;; Transform can have id/name when exists, or be nil when deleted
   [:transform {:optional true} [:maybe [:map {:closed true}
                                         [:id {:optional true} pos-int?]
                                         [:name {:optional true} :string]
                                         [:deleted {:optional true} :boolean]
                                         [:collection_id {:optional true} [:maybe pos-int?]]
                                         [:collection {:optional true} [:maybe :map]]
                                         [:tag_ids {:optional true} [:sequential pos-int?]]]]]])

(comment
  ;; Examples
  [{:id 1
    :name "Gadget Products"
    :source {:type "query"
             :query {:database 1
                     :type "native",
                     :native {:query "SELECT * FROM PRODUCTS WHERE CATEGORY = 'Gadget'"
                              :template-tags {}}}}
    :target {:type "table"
             :schema "transforms"
             :name "gadget_products"}}])

(api.macros/defendpoint :get "/" :- [:sequential TransformResponse]
  "Get a list of transforms."
  [_route-params
   query-params :-
   [:map {:closed true}
    [:last-run-start-time {:optional true} [:maybe ms/NonBlankString]]
    [:last-run-statuses {:optional true} [:maybe (ms/QueryVectorOf [:enum "started" "succeeded" "failed" "timeout"])]]
    [:tag-ids {:optional true} [:maybe (ms/QueryVectorOf ms/IntGreaterThanOrEqualToZero)]]
    [:database-id {:optional true} [:maybe ms/PositiveInt]]]]
  (map #(update % :last_run transforms-base.u/present-run) (transforms.core/get-transforms query-params)))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
(api.macros/defendpoint :post "/" :- TransformResponse
  "Create a new transform."
  [_route-params
   _query-params
   body :- [:map {:closed true}
            [:name :string]
            [:description {:optional true} [:maybe :string]]
            [:source ::transforms.schema/transform-source]
            [:target ::transforms.schema/transform-target]
            [:run_trigger {:optional true} ::transforms.schema/run-trigger]
            [:tag_ids {:optional true} [:sequential ms/PositiveInt]]
            [:collection_id {:optional true} [:maybe ms/PositiveInt]]
            [:owner_user_id {:optional true} [:maybe ms/PositiveInt]]
            [:owner_email {:optional true} [:maybe :string]]]]
  (transforms.core/check-feature-enabled! (transforms.u/->definition body))
  (api/create-check :model/Transform body)
  (-> (transforms.core/create-transform! body)
      transforms.u/add-source-readable))

(api.macros/defendpoint :get "/:id" :- TransformResponse
  "Get a specific transform. `id` is a numeric id or an entity id."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/IdOrEntityId]]]
  (let [transform (transforms.core/get-transform (eid-translation/->id-or-404 :model/Transform id))]
    (-> transform
        (u/update-some :last_run transforms-base.u/present-run)
        (assoc :requestable_indexes (transforms.core/requestable-indexes (transforms.u/->definition transform))))))

(api.macros/defendpoint :get "/:id/dependencies" :- [:sequential TransformResponse]
  "Get the dependencies of a specific transform."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/read-check :model/Transform id)
  (let [id->transform (transforms-rest.db/transforms-by-id)
        {graph :dependencies} (transforms.core/transform-ordering #{id} (vals id->transform))
        dep-ids         (get graph id)
        dependencies    (map id->transform dep-ids)]
    (->> (t2/hydrate dependencies :creator :owner :can_read :can_write :can_run)
         transforms.u/add-source-readable)))

(api.macros/defendpoint :get "/run" :- [:map {:closed true}
                                        [:data [:sequential TransformRunResponse]]
                                        [:limit pos-int?]
                                        [:offset :int]
                                        [:total :int]]
  "Get transform runs based on a set of filter params."
  {:paging [:limit :offset]}
  [_route-params
   query-params :-
   [:map {:closed true}
    [:sort-column    {:optional true} [:enum "transform-name" "start-time" "end-time" "status" "run-method" "transform-tags" "duration"]]
    [:sort-direction {:optional true} [:enum "asc" "desc"]]
    [:transform-ids {:optional true} [:maybe (ms/QueryVectorOf ms/PositiveInt)]]
    [:statuses {:optional true} [:maybe (ms/QueryVectorOf [:enum "started" "succeeded" "failed" "timeout"])]]
    [:transform-tag-ids {:optional true} [:maybe (ms/QueryVectorOf ms/IntGreaterThanOrEqualToZero)]]
    [:start-time {:optional true} [:maybe ms/NonBlankString]]
    [:end-time {:optional true} [:maybe ms/NonBlankString]]
    [:run-methods {:optional true} [:maybe (ms/QueryVectorOf [:enum "manual" "cron"])]]
    [:user-id {:optional true} [:maybe ms/PositiveInt]]]]
  (api/check-data-studio-access)
  (-> (transforms.core/paged-runs (assoc query-params
                                         :offset (request/offset)
                                         :limit  (request/limit)))
      (update :data #(map transforms-base.u/present-run %))))

(def ^:private RunSummaryResponse
  "One row of the unified runs listing: a job run, a manual DAG-reprocess run, or a standalone
  transform run (one not belonging to a job/DAG run). Identified by `(run_type, id)`; `entity_id`
  is the id of the associated job/transform (nil if it was deleted) and `name` its name — live if
  it still exists, otherwise the name snapshotted at run start. `direction` and `transform_count`
  (the number of transforms the run's plan selected to run) are set only for DAG runs."
  [:map {:closed true}
   [:run_type [:enum :job :dag :transform]]
   [:id pos-int?]
   [:entity_id [:maybe pos-int?]]
   [:name [:maybe [:or :string LocalizedString]]]
   [:direction [:maybe [:enum :upstream :downstream]]]
   [:transform_count [:maybe pos-int?]]
   [:run_method [:maybe :keyword]]
   [:status [:enum :started :succeeded :failed :timeout :canceled :canceling]]
   [:is_active [:maybe :boolean]]
   [:start_time :any]
   [:end_time {:optional true} [:maybe :any]]
   [:message [:maybe :string]]
   [:user_id [:maybe pos-int?]]])

(api.macros/defendpoint :get "/runs" :- [:map {:closed true}
                                         [:data [:sequential RunSummaryResponse]]
                                         [:limit pos-int?]
                                         [:offset :int]
                                         [:total :int]]
  "Paginated unified run history: every row is a root run — a job run, a manual DAG-reprocess run,
  or a standalone transform run — never a member run of a job/DAG (those are listed by `GET /run`
  and the per-run `transform-runs` endpoints).

  `types` selects which kinds to include (all by default); `transform-ids` narrows to runs that ran
  any of the given transforms. The remaining filters work as in `GET /run`."
  {:paging [:limit :offset]}
  [_route-params
   query-params :-
   [:map {:closed true}
    [:types {:optional true} [:maybe (ms/QueryVectorOf (ms/enum-decode-keyword [:job :dag :transform]))]]
    [:statuses {:optional true} [:maybe (ms/QueryVectorOf [:enum "started" "succeeded" "failed" "timeout" "canceled" "canceling"])]]
    [:run-methods {:optional true} [:maybe (ms/QueryVectorOf [:enum "manual" "cron"])]]
    [:start-time {:optional true} [:maybe ms/NonBlankString]]
    [:end-time {:optional true} [:maybe ms/NonBlankString]]
    [:transform-ids {:optional true} [:maybe (ms/QueryVectorOf ms/PositiveInt)]]
    [:sort-column {:optional true} [:maybe (ms/enum-decode-keyword [:start_time :end_time])]]
    [:sort-direction {:optional true} [:maybe (ms/enum-decode-keyword [:asc :desc])]]]]
  (api/check-data-studio-access)
  (-> (transforms.core/paged-run-summaries (assoc query-params
                                                  :offset (request/offset)
                                                  :limit  (request/limit)))
      (update :data transforms.core/present-run-summaries)))

(api.macros/defendpoint :get "/run/:run-id" :- TransformRunResponse
  "Get a transform run by ID."
  [{:keys [run-id]} :- [:map {:closed true}
                        [:run-id ms/PositiveInt]]]
  (api/check-data-studio-access)
  (-> (api/read-check :model/TransformRun run-id)
      (t2/hydrate [:transform :collection :transform_tag_ids])
      transforms-base.u/present-run))

(api.macros/defendpoint :put "/:id" :- TransformResponse
  "Update a transform. `id` is a numeric id or an entity id."
  [{id-or-entity-id :id} :- [:map {:closed true}
                             [:id ms/IdOrEntityId]]
   _query-params
   body :- [:map {:closed true}
            [:name {:optional true} :string]
            [:description {:optional true} [:maybe :string]]
            [:source {:optional true} ::transforms.schema/transform-source]
            [:target {:optional true} ::transforms.schema/transform-target]
            [:run_trigger {:optional true} ::transforms.schema/run-trigger]
            [:tag_ids {:optional true} [:sequential ms/PositiveInt]]
            [:collection_id {:optional true} [:maybe ms/PositiveInt]]
            [:owner_user_id {:optional true} [:maybe ms/PositiveInt]]
            [:owner_email {:optional true} [:maybe :string]]]]
  (let [id (eid-translation/->id-or-404 :model/Transform id-or-entity-id)]
    (api/write-check :model/Transform id)
    (transforms.core/update-transform! id body)))

(api.macros/defendpoint :delete "/:id" :- :nil
  "Delete a transform. `id` is a numeric id or an entity id."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/IdOrEntityId]]]
  (transforms.core/delete-transform! (api/write-check :model/Transform (eid-translation/->id-or-404 :model/Transform id))))

(api.macros/defendpoint :delete "/:id/table" :- :nil
  "Delete a transform's output table."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/write-check :model/Transform id)
  (transforms-base.u/delete-target-table-by-id! id)
  nil)

(api.macros/defendpoint :delete "/collection/:id" :- :nil
  "Delete a transforms folder, its subfolders and every transform in them. With `delete-tables`, also drop their
  output tables."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   {:keys [delete-tables]} :- [:map {:closed true}
                               [:delete-tables {:default false} [:maybe ms/BooleanValue]]]]
  (transforms.core/delete-transforms-folder! (api/write-check :model/Collection id) (boolean delete-tables)))

(defn- check-can-run
  "Returns `transform`. Throws a 403 unless its `:can_run` is true for the current user."
  [transform]
  (api/check-403 (:can_run (t2/hydrate transform :can_run)))
  transform)

(api.macros/defendpoint :post "/:id/cancel" :- :nil
  "Cancel the current run for a given transform.

  A cancel is a request, which the process that executes the run acts on. With `force`, the run is finished at once,
  with no wait for that process. That is for a run whose process is gone, which nothing else finishes on an instance
  that runs with its scheduler disabled; until it is finished, the transform can not run again. Only a superuser may
  force: a forced run that a live process still executes is marked canceled while its work goes on."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   {:keys [force]} :- [:map {:closed true}
                       [:force {:default false} [:maybe ms/BooleanValue]]]]
  (let [transform (check-can-run (api/read-check :model/Transform id))
        run       (api/check-404 (transforms.core/running-run-for-transform-id id))]
    (if force
      (do
        (api/check-superuser)
        (transforms.core/force-cancel-run! run))
      (do
        (transform-run-cancelation/mark-cancel-started-run! (:id run))
        (when (transforms-base.u/python-transform? transform)
          ;; The cancelation row was just inserted with DB `current_timestamp`; `now` is within a
          ;; few ms of that and fine for the latency histogram, and avoids the perf/complexity cost of
          ;; getting the exact timestamp back out of the DB.
          (transforms.core/cancel-run! run (OffsetDateTime/now))))))
  nil)

(api.macros/defendpoint :post "/:id/reset-checkpoint" :- :nil
  "Reset the stored checkpoint for an incremental transform."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]]
  (check-can-run (api/read-check :model/Transform id))
  (transform/update-transforms! [{:id id :last_checkpoint_value nil}])
  nil)

(mu/defn- check-feature-and-lock! :- :nil
  "Check that the transform's premium features are enabled and that transforms are not locked by the
  trial quota."
  [transform :- ::transforms.schema/transform]
  (transforms.core/check-feature-enabled! (transforms.u/->definition transform))
  (api/check (not (transforms.core/transform-locked? (transforms.u/->definition transform)))
             [402 {:message    (deferred-tru "Transforms are temporarily locked because the trial quota has been reached.")
                   :error-code "metabase_transforms_locked"}])
  nil)

(mu/defn run-transform! :- ::transforms-rest.schema/async-run-response
  "Run a transform. Returns a 202 response with run_id.
   The transform must already be fetched and validated."
  [transform :- ::transforms.schema/transform]
  (check-feature-and-lock! transform)
  (transforms-rest.api.u/async-run-response
   (deferred-tru "Transform run started")
   :run_id
   (fn [start-promise]
     (transforms.core/execute! transform {:start-promise start-promise
                                          :run-method    :manual
                                          :user-id       api/*current-user-id*}))))

(api.macros/defendpoint :post "/:id/run" :- [:map
                                             [:status [:= 202]]
                                             [:body [:map {:closed true}
                                                     [:message :any]
                                                     [:run_id [:maybe pos-int?]]]]]
  "Run a transform."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (run-transform! (check-can-run (api/read-check :model/Transform id))))

(api.macros/defendpoint :post "/:id/run-dag" :- [:map
                                                 [:status [:= 202]]
                                                 [:body [:map {:closed true}
                                                         [:message :any]
                                                         [:dag_run_id [:maybe pos-int?]]]]]
  "Trigger a DAG-reprocess run starting from a single transform: runs the transform and every
  transform in its transitive dependency closure. Returns a 202 with the created `dag_run_id`, or a
  nil `dag_run_id` when nothing was run (a DAG run for this transform is already in progress, or the
  closure is empty).

  `direction` selects which transforms are included:
  - `upstream`   — the seed transform plus all transforms it depends on
  - `downstream` — the seed transform plus all transforms that depend on it"
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   _query-params
   {:keys [direction]} :- [:map {:closed true}
                           [:direction (ms/enum-decode-keyword transforms.dag-run/dag-directions)]]]
  (check-feature-and-lock! (check-can-run (api/read-check :model/Transform id)))
  (transforms-rest.api.u/async-run-response
   (deferred-tru "DAG run started")
   :dag_run_id
   (fn [start-promise]
     (transforms.core/run-dag! id {:direction     direction
                                   :user-id       api/*current-user-id*
                                   :start-promise start-promise}))))

(api.macros/defendpoint :get "/:id/dag-transforms" :- [:sequential [:map {:closed true}
                                                                    [:id pos-int?]
                                                                    [:name :string]]]
  "Preview the transforms a DAG reprocess from this transform would run (see `POST /:id/run-dag`),
  in execution order."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   {:keys [direction]} :- [:map {:closed true} [:direction (ms/enum-decode-keyword transforms.dag-run/dag-directions)]]]
  (api/read-check :model/Transform id)
  (mapv (fn [{xform-id :id, xform-name :name}]
          {:id xform-id, :name xform-name})
        (transforms.core/dag-run-transforms id direction)))

(def ^{:arglists '([request respond raise])} routes
  "`/api/transform` routes."
  (handlers/routes
   (api.macros/ns-handler *ns* +auth)))

(def ^{:arglists '([request respond raise])} transform-dag-run-routes
  "`/api/transform-dag-run` routes."
  (api.macros/ns-handler 'metabase.transforms-rest.api.transform-dag-run +auth))

(def ^{:arglists '([request respond raise])} transform-tag-routes
  "`/api/transform-tag` routes."
  (api.macros/ns-handler 'metabase.transforms-rest.api.transform-tag +auth))

(def ^{:arglists '([request respond raise])} transform-job-routes
  "`/api/transform-job` routes."
  (api.macros/ns-handler 'metabase.transforms-rest.api.transform-job +auth))
