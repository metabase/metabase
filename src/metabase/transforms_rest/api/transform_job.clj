(ns metabase.transforms-rest.api.transform-job
  (:require
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.app-db.core :as mdb]
   [metabase.models.interface :as mi]
   [metabase.request.core :as request]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms-rest.api.util :as transforms-rest.api.u]
   [metabase.transforms-rest.db :as transforms-rest.db]
   [metabase.transforms.core :as transforms.core]
   [metabase.transforms.models.transform-job :as transform-job]
   [metabase.transforms.schema :as transforms.schema]
   [metabase.transforms.util :as transforms.u]
   [metabase.util.cron :as u.cron]
   [metabase.util.i18n :refer [deferred-tru LocalizedString]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private ui-display-types [:cron/raw :cron/builder])

(mr/def ::hydrated-job
  [:merge
   ::transforms.schema/transform-job
   [:map {:closed true}
    [:tag_ids   {:optional true} [:sequential ms/PositiveInt]]
    [:last_run  {:optional true} [:maybe ::transforms.schema/transform-job-run]]
    [:can_run   {:optional true} :boolean]
    [:can_write {:optional true} :boolean]]])

(mr/def ::job-with-next-run
  [:merge
   ::hydrated-job
   [:map {:closed true}
    [:next_run {:optional true} [:map {:closed true} [:start_time :string]]]]])

(def ^:private LastRunResponse
  "Schema for a job's last run information."
  [:map {:closed true}
   [:id pos-int?]
   [:job_id pos-int?]
   [:job_name {:optional true} [:maybe :string]]
   [:job_entity_id {:optional true} [:maybe ms/NanoIdString]]
   [:run_method :keyword]
   [:status [:enum :started :succeeded :failed :timeout :canceled]]
   [:is_active [:maybe :boolean]]
   [:start_time :any]
   [:end_time {:optional true} [:maybe :any]]
   [:message [:maybe :string]]
   [:created_at :any]
   [:updated_at :any]])

(def ^:private NextRunResponse
  [:map {:closed true}
   [:start_time :any]])

(def ^:private TransformJobResponse
  [:map {:closed true}
   [:id pos-int?]
   [:name [:or :string LocalizedString]]
   [:description [:maybe [:or :string LocalizedString]]]
   [:schedule :string]
   [:ui_display_type [:enum :cron/raw :cron/builder]]
   [:active :boolean]
   [:entity_id [:maybe ms/NanoIdString]]
   [:created_at :any]
   [:updated_at :any]
   [:built_in_type {:optional true} [:maybe :string]]
   [:tag_ids {:optional true} [:sequential pos-int?]]
   [:last_run {:optional true} [:maybe LastRunResponse]]
   [:next_run {:optional true} [:maybe NextRunResponse]]
   [:can_run {:optional true} :boolean]
   [:can_write {:optional true} :boolean]])

(def ^:private CreatorResponse
  [:map {:closed true}
   [:id pos-int?]
   [:email :string]
   [:date_joined {:optional true} :any]
   [:first_name [:maybe :string]]
   [:last_name [:maybe :string]]
   [:last_login {:optional true} [:maybe :any]]
   [:is_superuser {:optional true} :boolean]
   [:is_qbnewb {:optional true} :boolean]
   [:is_data_analyst {:optional true} :boolean]
   [:tenant_id {:optional true} [:maybe :string]]
   [:common_name {:optional true} [:maybe :string]]])

(def ^:private TransformResponse
  [:map
   [:id pos-int?]
   [:name :string]
   [:description [:maybe :string]]
   [:source :any]
   [:target :any]
   [:source_type :keyword]
   [:entity_id [:maybe ms/NanoIdString]]
   [:created_at :any]
   [:updated_at :any]
   [:creator_id pos-int?]
   [:collection_id [:maybe pos-int?]]
   [:run_trigger {:optional true} [:maybe :keyword]]
   [:dependency {:optional true} :boolean]
   [:scheduled {:optional true} :boolean]
   [:creator CreatorResponse]])

(api.macros/defendpoint :post "/" :- TransformJobResponse
  "Create a new transform job."
  [_route-params
   _query-params
   {:keys [name description schedule ui_display_type tag_ids]} :- [:map {:closed true}
                                                                   [:name ms/NonBlankString]
                                                                   [:description {:optional true} [:maybe ms/NonBlankString]]
                                                                   [:schedule ::transforms.schema/transform-job.schedule]
                                                                   [:ui_display_type
                                                                    {:default :cron/raw}
                                                                    (ms/enum-decode-keyword ui-display-types)]
                                                                   [:tag_ids {:optional true} [:sequential ms/PositiveInt]]]]
  (log/info "Creating transform job with schedule:" schedule)
  (u.cron/check-schedule schedule)
  (when (seq tag_ids)
    (let [existing-tags (transforms-rest.db/existing-tag-ids tag_ids)]
      (api/check-400 (= (set tag_ids) existing-tags)
                     (deferred-tru "Some tag IDs do not exist"))))
  (let [job-data {:name            name
                  :description     description
                  :schedule        schedule
                  :ui_display_type ui_display_type}
        _        (api/create-check :model/TransformJob (assoc job-data :tag_ids tag_ids))
        job      (first (transform-job/create-transform-jobs! [(cond-> job-data (seq tag_ids) (assoc :tag_ids tag_ids))]))]
    ;; Return with hydrated tag_ids
    (t2/hydrate job :tag_ids :can_run :can_write)))

(api.macros/defendpoint :put "/active" :- [:map {:closed true}
                                           [:updated :int]
                                           [:failed :int]]
  "Activate or deactivate every transform job. Inactive jobs do not run on schedule. Manual runs
  via `POST /api/transform-job/:job-id/run` ignore this flag.

  Reports per-job outcome counts: `:updated` (successfully flipped) and `:failed` (raised an
  error during the flip — the row update or Quartz write failed and was logged)."
  [_route-params
   _query-params
   {:keys [active]} :- [:map {:closed true} [:active :boolean]]]
  (api/check-superuser)
  (log/info "Setting active =" active "on all transform jobs")
  (let [op         (if active transform-job/activate-job! transform-job/deactivate-job!)
        verb       (if active "activate" "deactivate")
        candidates (transforms-rest.db/jobs-with-active-flag (not active))
        try-op     (fn [job]
                     (try
                       (op (:id job))
                       :ok
                       (catch Throwable t
                         (log/errorf "Failed to %s transform job %d: %s" verb (:id job) (ex-message t))
                         :failed)))
        outcomes   (frequencies (map try-op candidates))]
    {:updated (get outcomes :ok 0)
     :failed  (get outcomes :failed 0)}))

(api.macros/defendpoint :put "/:job-id" :- TransformJobResponse
  "Update a transform job."
  [{:keys [job-id]} :- [:map {:closed true}
                        [:job-id ms/PositiveInt]]
   _query-params
   {tag-ids :tag_ids
    :keys [name description schedule ui_display_type active]} :- [:map {:closed true}
                                                                  [:name {:optional true} ms/NonBlankString]
                                                                  [:description {:optional true} [:maybe ms/NonBlankString]]
                                                                  [:schedule {:optional true} ::transforms.schema/transform-job.schedule]
                                                                  [:ui_display_type
                                                                   {:optional true}
                                                                   (ms/enum-decode-keyword ui-display-types)]
                                                                  [:active {:optional true} :boolean]
                                                                  [:tag_ids {:optional true} [:sequential ms/PositiveInt]]]]
  (log/info "Updating transform job" job-id)
  (let [existing-job (t2/hydrate (transforms-rest.db/job job-id) :tag_ids)]
    (api/update-check (api/check-404 existing-job) (m/assoc-some nil :tag_ids tag-ids))
    (when (and schedule (not= schedule (:schedule existing-job)))
      (u.cron/check-schedule schedule))
    (when (seq tag-ids)
      (let [existing-tags (transforms-rest.db/existing-tag-ids tag-ids)]
        (api/check-400 (= (set tag-ids) existing-tags)
                       (deferred-tru "Some tag IDs do not exist"))))
    (when-let [updates (m/assoc-some nil
                                     :name name
                                     :description description
                                     :schedule schedule
                                     :ui_display_type ui_display_type
                                     :tag_ids tag-ids)]
      (transform-job/update-transform-job! job-id updates))
    (when (some? active)
      (if active
        (transform-job/activate-job! job-id)
        (transform-job/deactivate-job! job-id)))
    (-> (transforms-rest.db/job job-id)
        (t2/hydrate :tag_ids :last_run :can_run :can_write)
        (update :last_run transforms-base.u/present-run))))

(api.macros/defendpoint :delete "/:job-id" :- nil
  "Delete a transform job."
  [{:keys [job-id]} :- [:map {:closed true} [:job-id ms/PositiveInt]]]
  (log/info "Deleting transform job" job-id)
  (api/write-check (t2/hydrate (transforms-rest.db/job job-id) :tag_ids))
  (transform-job/delete-transform-jobs! [job-id])
  api/generic-204-no-content)

(api.macros/defendpoint :post "/:job-id/run" :- [:map
                                                 [:status [:= 202]]
                                                 [:body [:map {:closed true}
                                                         [:message :any]
                                                         [:job_run_id [:maybe pos-int?]]]]]
  "Run a transform job manually. Returns a 403 unless the job's `can_run` is true: the user can read the job, it
  has tags, and the request is in the default remote sync worktree. Otherwise returns a 202 with the created
  `job_run_id`, or a nil `job_run_id` when nothing was run (the job is already running, or its tags hold no
  transforms). By default, the run skips each transform that it includes only as a dependency of a tagged transform,
  if that transform has succeeded and none of its schedules has fired since its last success. With `run_all` true, it
  runs them all."
  [{:keys [job-id]} :- [:map {:closed true} [:job-id ms/PositiveInt]]
   _query-params
   {:keys [run_all]} :- [:map {:closed true}
                         [:run_all {:default false} :boolean]]]
  (log/info "Manual run of transform job" job-id)
  (api/check-403 (:can_run (t2/hydrate (api/read-check (transforms-rest.db/job job-id)) :can_run)))
  (transforms-rest.api.u/async-run-response
   (deferred-tru "Job run started")
   :job_run_id
   (fn [start-promise]
     (transforms.core/run-job! job-id {:run-method       :manual
                                       :user-id          api/*current-user-id*
                                       :skip-fresh-deps? (not run_all)
                                       :start-promise    start-promise}))))

(api.macros/defendpoint :get "/:job-id" :- TransformJobResponse
  "Get a transform job by ID."
  [{:keys [job-id]} :- [:map {:closed true}
                        [:job-id ms/PositiveInt]]]
  (log/info "Getting transform job" job-id)
  (-> (api/read-check (transforms-rest.db/job job-id))
      (t2/hydrate :tag_ids :last_run :can_run :can_write)
      (update :last_run transforms-base.u/present-run)))

(mu/defn- add-next-run :- ::job-with-next-run
  [{id :id :as job} :- ::hydrated-job]
  (if-let [start-time (-> id transforms.core/existing-trigger :next-fire-time)]
    (assoc job :next_run {:start_time (str (transforms-base.u/->instant start-time))})
    job))

(api.macros/defendpoint :get "/:job-id/transforms" :- [:sequential TransformResponse]
  "Get the transforms of job specified by the job's ID."
  [{:keys [job-id]} :- [:map {:closed true}
                        [:job-id ms/PositiveInt]]]
  (log/info "Getting the transforms of transform job" job-id)
  (api/check-404 (transforms-rest.db/job-pk job-id))
  (let [transforms   (transforms.core/job-transforms job-id)
        models-cache (transforms.u/prefetch-source-models transforms)]
    (api/check-403 (every? mi/can-read? (transforms.core/assoc-permissions transforms models-cache [:can_read])))
    (-> (t2/hydrate transforms :creator)
        (transforms.u/add-source-readable models-cache))))

(api.macros/defendpoint :get "/" :- [:sequential TransformJobResponse]
  "Get all transform jobs."
  [_route-params
   {:keys [last-run-start-time next-run-start-time last-run-statuses tag-ids]} :-
   [:map {:closed true}
    [:last-run-start-time {:optional true} [:maybe ms/NonBlankString]]
    [:next-run-start-time {:optional true} [:maybe ms/NonBlankString]]
    [:last-run-statuses {:optional true} [:maybe (ms/QueryVectorOf [:enum "started" "succeeded" "failed" "timeout"])]]
    [:tag-ids {:optional true} [:maybe (ms/QueryVectorOf ms/IntGreaterThanOrEqualToZero)]]]]
  (log/info "Getting all transform jobs")
  (api/check-data-studio-access)
  (let [jobs (transforms-rest.db/jobs)]
    (t2/hydrate
     (into []
           (comp (map add-next-run)
                 (transforms-base.u/->date-field-filter-xf [:last_run :start_time] last-run-start-time)
                 (transforms-base.u/->date-field-filter-xf [:next_run :start_time] next-run-start-time)
                 (transforms-base.u/->status-filter-xf [:last_run :status] last-run-statuses)
                 (transforms-base.u/->tag-filter-xf [:tag_ids] tag-ids)
                 (map #(update % :last_run transforms-base.u/present-run))
                 (map #(update % :next_run transforms-base.u/present-run)))
           (t2/hydrate jobs :tag_ids :last_run))
     :can_run :can_write)))

(def ^:private JobRunResponse
  [:map {:closed true}
   [:id pos-int?]
   [:job_id pos-int?]
   [:job_name {:optional true} [:maybe :string]]
   [:job_entity_id {:optional true} [:maybe ms/NanoIdString]]
   [:run_method :keyword]
   [:status [:enum :started :succeeded :failed :timeout :canceled]]
   [:is_active [:maybe :boolean]]
   [:start_time :any]
   [:end_time {:optional true} [:maybe :any]]
   [:message [:maybe :string]]
   [:created_at :any]
   [:updated_at :any]])

(api.macros/defendpoint :get "/:job-id/runs" :- [:map {:closed true}
                                                 [:data [:sequential JobRunResponse]]
                                                 [:limit pos-int?]
                                                 [:offset :int]
                                                 [:total :int]]
  "Get paginated run history for a transform job."
  {:paging [:limit :offset]}
  [{:keys [job-id]} :- [:map {:closed true} [:job-id ms/PositiveInt]]
   query-params :- [:map {:closed true}
                    [:status {:optional true} [:maybe [:enum "started" "succeeded" "failed" "timeout" "canceled"]]]
                    [:run-method {:optional true} [:maybe [:enum "manual" "cron"]]]
                    [:start-time {:optional true} [:maybe ms/NonBlankString]]
                    [:sort-column {:optional true} [:maybe [:enum "start_time" "end_time"]]]
                    [:sort-direction {:optional true} [:maybe [:enum "asc" "desc"]]]]]
  (api/read-check :model/TransformJob job-id)
  (-> (transforms.core/paged-job-runs (assoc query-params
                                             :job-id job-id
                                             :offset (request/offset)
                                             :limit  (request/limit)))
      (update :data #(map transforms-base.u/present-run %))))

(api.macros/defendpoint :get "/:job-id/runs/:run-id/transform-runs" :- [:sequential transforms-rest.api.u/MemberTransformRunResponse]
  "Get the transform runs that made up a specific job run."
  [{:keys [job-id run-id]} :- [:map {:closed true}
                               [:job-id ms/PositiveInt]
                               [:run-id ms/PositiveInt]]
   _query-params]
  (api/read-check :model/TransformJob job-id)
  (api/check-404 (transforms-rest.db/job-run run-id job-id))
  (let [runs (transforms.core/transform-runs-for-job-run run-id)]
    (->> (t2/hydrate runs [:transform :collection :transform_tag_ids])
         (map transforms-base.u/present-run))))

(api.macros/defendpoint :post "/:job-id/runs/:run-id/cancel" :- :nil
  "Cancel an in-progress job run and request cancellation of its still-running transforms, refused with a 403 in a
  remote sync worktree other than the default one."
  [{:keys [job-id run-id]} :- [:map {:closed true}
                               [:job-id ms/PositiveInt]
                               [:run-id ms/PositiveInt]]]
  (api/read-check :model/TransformJob job-id)
  (api/check-403 (not (mdb/non-default-worktree?)))
  (api/check-404 (transforms-rest.db/job-run run-id job-id))
  (api/check-400 (transforms.core/cancel-job-run! run-id))
  nil)

(def ^{:arglists '([request respond raise])} routes
  "`/api/transform-job` routes."
  (api.macros/ns-handler *ns* +auth))
