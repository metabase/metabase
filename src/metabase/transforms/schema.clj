(ns metabase.transforms.schema
  (:require
   [malli.util :as mut]
   [metabase.config.core :as config]
   [metabase.indexes.schema :as indexes.schema]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.util.cron :as u.cron]
   [metabase.util.date-2 :as u.date]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::lookback
  "A lookback window: each run re-reads source rows up to `value` `unit`s behind the checkpoint,
  so late-arriving rows older than the watermark still get picked up. Only supported for
  temporal checkpoint columns."
  [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case}
   [:value pos-int?]
   [:unit (into [:enum] (map name) (sort u.date/add-units))]])

(mr/def ::checkpoint-strategy
  [:map {:closed true}
   [:type [:= "checkpoint"]]
   [:checkpoint-filter-field-id {:optional true} ::lib.schema.id/field-or-older-export-id]
   [:lookback {:optional true} [:maybe ::lookback]]])

(mr/def ::source-incremental-strategy
  [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
           :dispatch         :type}
   ["checkpoint" ::checkpoint-strategy]])

(mr/def ::query-source
  "The `:source` of a query transform: its MBQL 5 query, normalized from legacy MBQL where a client or a serdes export
  still writes it."
  [:map {:closed true}
   [:type {:decode/normalize lib.schema.common/normalize-keyword} [:= :query]]
   [:query ::lib-be.schema/maybe-legacy-query]
   [:source-incremental-strategy {:optional true} ::source-incremental-strategy]])

(mr/def ::python-source
  "The `:source` of a Python transform: its script and the tables it reads."
  [:map {:closed true}
   [:source-database {:optional true} [:maybe ::lib.schema.id/database-or-older-export-id]]
   ;; NB: if source is checkpoint, only one table allowed
   [:source-tables   {:decode/normalize #(cond-> % (map? %) (-> (update-keys name) transforms-base.u/source-tables-map->vec))}
    [:sequential ::transforms-base.u/source-table-entry]]
   [:type {:decode/normalize lib.schema.common/normalize-keyword} [:= :python]]
   [:body :string]
   [:source-incremental-strategy {:optional true} ::source-incremental-strategy]])

(mr/def ::transform-source
  "The `:source` of a transform, by its `:type`."
  [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
           :dispatch         (comp keyword :type)}
   [:query  ::query-source]
   [:python ::python-source]])

(mr/def ::append-config
  [:map {:closed true} [:type [:= "append"]]])

(mr/def ::merge-key-column
  "One column of a merge unique key. Carries a resolved `:field-id` when the target column is known,
  degrading to a `:name` ref when the target table doesn't exist yet (mirrors `::source-table-entry`)."
  [:map {:closed true}
   [:name {:optional true} ms/NonBlankString]
   [:field-id {:optional true} [:maybe ::lib.schema.id/field]]])

(mr/def ::merge-config
  [:map {:closed true}
   [:type [:= "merge"]]
   [:unique-key [:sequential ::merge-key-column]]])

(mr/def ::target-incremental-strategy
  [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
           :dispatch         :type}
   ["append" ::append-config]
   ["merge"  ::merge-config]])

(mr/def ::table-target
  [:map {:closed true}
   [:database {:optional true} [:maybe ::lib.schema.id/database]]
   [:type [:= "table"]]
   [:schema {:optional true} [:maybe ms/NonBlankString]]
   [:name :string]])

(mr/def ::table-incremental-target
  [:map {:closed true}
   [:database {:optional true} [:maybe ::lib.schema.id/database]]
   [:type [:= "table-incremental"]]
   [:schema {:optional true} [:maybe ms/NonBlankString]]
   [:name :string]
   [:target-incremental-strategy ::target-incremental-strategy]])

(mr/def ::transform-target
  [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
           :dispatch         :type}
   ["table" ::table-target]
   ["table-incremental" ::table-incremental-target]])

(mr/def ::id pos-int?)

(mr/def ::transform.source
  "The `:source` column of a Transform, decoded."
  ::transform-source)

(mr/def ::transform.target
  "The `:target` column of a Transform, decoded."
  ::transform-target)

(mr/def ::transform.table-dependency
  "One entry of the `:table_dependencies` column of a Transform, decoded."
  :metabase.transforms-base.schema/table-dependency)

(mr/def ::transform.owner
  "The `:owner` hydrated onto a Transform: its owning User, or just the `:email` of an owner outside Metabase."
  [:or
   :metabase.users.schema/user
   [:map {:closed true} [:email :string]]])

(mr/def ::localized-label
  "A user-facing label: a string, or one translated when it is rendered."
  [:or :string mu/localized-string-schema])

(mr/def ::requestable-index-field
  "One form field for requesting an index of some kind, as a driver describes it."
  [:map {:closed true}
   [:name         :string]
   [:display-name ::localized-label]
   [:description  {:optional true} ::localized-label]
   [:type         [:enum :string :boolean :select :integer :columns]]
   [:required     {:optional true} :boolean]
   [:directions   {:optional true} :boolean]
   [:options      {:optional true} [:sequential [:map {:closed true}
                                                 [:name  ::localized-label]
                                                 [:value :string]]]]])

(mr/def ::requestable-index-method
  "One kind of index a Transform's target table can have, as its driver describes it."
  [:map {:closed true}
   [:display-name ::localized-label]
   [:description  {:optional true} ::localized-label]
   [:lifecycle    [:enum :standalone :inline]]
   [:fields       [:sequential ::requestable-index-field]]])

(mr/def ::requestable-indexes
  "The kinds of index a Transform's target table can have, by kind."
  (into [:map {:closed true}]
        (for [kind indexes.schema/index-kinds]
          [kind {:optional true} ::requestable-index-method])))

(mr/def ::transform.row
  "Every column of a Transform, with its default if it has one. The schemas of a Transform select theirs from it and
  say which they require."
  [:map {:closed true}
   [:id                    ::lib.schema.id/transform]
   [:name                  :string]
   [:description           [:maybe :string]]
   [:source                ::transform.source]
   [:target                ::transform.target]
   [:entity_id             ms/NanoIdString]
   [:created_at            [:maybe ms/TemporalInstant]]
   [:updated_at            [:maybe ms/TemporalInstant]]
   [:source_type           [:maybe [:or :keyword :string]]]
   [:creator_id            [:maybe ::lib.schema.id/user]]
   [:source_database_id    [:maybe ::lib.schema.id/database]]
   [:collection_id         [:maybe ::lib.schema.id/collection]]
   [:owner_user_id         [:maybe ::lib.schema.id/user]]
   [:owner_email           [:maybe :string]]
   [:target_db_id          [:maybe ::lib.schema.id/database]]
   [:last_checkpoint_value [:maybe :string]]
   [:target_table_id       [:maybe ::lib.schema.id/table]]
   [:table_dependencies    [:maybe [:sequential ::transform.table-dependency]]]])

(mr/def ::transform
  "A Transform as selected from the app DB: every column of `:transform`, plus what callers hydrate onto it or add for
  an API response."
  [:merge
   [:require-only ::transform.row [:id]]
   [:map {:closed true}
    [:creator             {:optional true} [:maybe :metabase.users.schema/user]]
    [:table               {:optional true} [:maybe [:ref :metabase.warehouse-schema.schema/table]]]
    [:last_run            {:optional true} [:maybe ::transform-run]]
    [:collection          {:optional true} [:maybe :metabase.collections.schema/collection-or-root]]
    [:owner               {:optional true} [:maybe ::transform.owner]]
    [:can_read            {:optional true} :boolean]
    [:can_write           {:optional true} :boolean]
    [:can_query           {:optional true} :boolean]
    [:can_run             {:optional true} :boolean]
    [:tag_ids             {:optional true} [:maybe [:sequential ::lib.schema.id/transform-tag]]]
    [:source_readable     {:optional true} :boolean]
    [:requestable_indexes {:optional true} [:maybe ::requestable-indexes]]]])

(mr/def ::run-trigger
  "What starts a Transform run: nothing, or the global schedule."
  (ms/enum-decode-keyword [:none :global-schedule]))

(mr/def ::transform.update
  "What an update of a Transform takes: its `:id` and the columns to change, every column of `:transform` and `:run_trigger`, which the model's hooks consume."
  [:merge
   [:partial
    [:select-keys ::transform.row
     [:id :name :description :source :target :entity_id :created_at :updated_at :source_type :creator_id
      :source_database_id :collection_id :owner_user_id :owner_email :target_db_id :last_checkpoint_value
      :target_table_id :table_dependencies]]
    [:id]]
   [:map {:closed true}
    [:run_trigger {:optional true} [:maybe ::run-trigger]]]])

(mr/def ::transform.update-with-tags
  "What the update of one Transform takes: the columns to change and the `:tag_ids` it has afterwards."
  [:merge
   (mut/dissoc ::transform.update :id)
   [:map {:closed true}
    [:tag_ids {:optional true} [:maybe [:sequential ::lib.schema.id/transform-tag]]]]])

(mr/def ::transform.revision
  "A Transform as a Revision stores it: its tracked columns."
  [:partial
   [:select-keys ::transform.row
    [:name :description :collection_id :owner_email :owner_user_id :source :source_database_id :source_type
     :target :target_db_id]]
   []])

(mr/def ::transform.definition
  "What a Transform computes and where it writes, as a client writes it."
  [:map {:closed true}
   [:name        :string]
   [:description {:optional true} [:maybe :string]]
   [:source      ::transform-source]
   [:target      ::transform-target]])

(mr/def ::transform-dag-run
  "A TransformDagRun as selected from the app DB: every column of `:transform_dag_run`."
  [:merge
   ::transform-dag-run.update
   [:map {:closed true}
    [:id                         ms/PositiveInt]]])

(mr/def ::transform-dag-run.update
  "What an update (or insert) of a TransformDagRun accepts: every column of `:transform_dag_run` except `id`, all optional."
  [:map {:closed true}
   [:source_transform_id        {:optional true} [:maybe ::lib.schema.id/transform]]
   [:source_transform_name      {:optional true} [:maybe :string]]
   [:source_transform_entity_id {:optional true} [:maybe ms/NanoIdString]]
   [:direction                  {:optional true} [:maybe [:or :keyword :string]]]
   [:transform_count            {:optional true} [:maybe :int]]
   [:status                     {:optional true} [:maybe [:or :keyword :string]]]
   [:is_active                  {:optional true} [:maybe :boolean]]
   [:start_time                 {:optional true} [:maybe ms/TemporalInstant]]
   [:end_time                   {:optional true} [:maybe ms/TemporalInstant]]
   [:message                    {:optional true} [:maybe :string]]
   [:user_id                    {:optional true} [:maybe ::lib.schema.id/user]]
   [:last_heartbeat             {:optional true} [:maybe ms/TemporalInstant]]
   [:created_at                 {:optional true} [:maybe ms/TemporalInstant]]
   [:updated_at                 {:optional true} [:maybe ms/TemporalInstant]]])

(mr/def ::transform-job.row
  "Every column of a TransformJob, with its default if it has one. The schemas of a TransformJob select theirs from
  it and say which they require."
  [:map {:closed true}
   [:id              ms/PositiveInt]
   [:name            [:or :string mu/localized-string-schema]]
   [:description     [:maybe [:or :string mu/localized-string-schema]]]
   [:schedule        ::transform-job.schedule]
   [:entity_id       ms/NanoIdString]
   [:created_at      [:maybe ms/TemporalInstant]]
   [:updated_at      [:maybe ms/TemporalInstant]]
   [:built_in_type   [:maybe [:string {:decode/normalize lib.schema.common/normalize-string-key}]]]
   [:ui_display_type [:and {:default "cron/raw"} ::lib.schema.common/keyword]]
   [:active          [:maybe :boolean]]])

(mr/def ::transform-job
  "A TransformJob as selected from the app DB: every column of `:transform_job`."
  [:require-only ::transform-job.row [:id]])

(mr/def ::transform-job.schedule
  "The `:schedule` column of a TransformJob: a Quartz cron expression."
  u.cron/CronScheduleString)

(mr/def ::transform-job.update
  "What an update of a TransformJob takes: its `:id` and the columns to change, every column of `:transform_job`."
  [:partial
   [:select-keys ::transform-job.row
    [:id :name :description :schedule :entity_id :created_at :updated_at :built_in_type :ui_display_type :active]]
   [:id]])

(mr/def ::transform-job.update-with-tags
  "What the update of one TransformJob takes: the columns to change and the `:tag_ids` the job has afterwards."
  [:merge
   (mut/dissoc ::transform-job.update :id)
   [:map {:closed true}
    [:tag_ids {:optional true} [:sequential ms/PositiveInt]]]])

(mr/def ::transform-job.create
  "What creating a TransformJob takes: its name and schedule, and optionally its description and display type, and for
  an import its entity id and built-in type."
  [:merge
   [:partial
    [:select-keys ::transform-job.row
     [:name :schedule :description :ui_display_type :entity_id :built_in_type]]
    [:name :schedule]]
   [:map {:closed true}
    [:tag_ids {:optional true} [:sequential ms/PositiveInt]]]])

(mr/def ::transform-job-run
  "A TransformJobRun as selected from the app DB: every column of `:transform_job_run`."
  [:merge
   ::transform-job-run.update
   [:map {:closed true}
    [:id             ms/PositiveInt]]])

(mr/def ::transform-job-run.update
  "What an update (or insert) of a TransformJobRun accepts: every column of `:transform_job_run` except `id`, all optional."
  [:map {:closed true}
   [:job_id         {:optional true} [:maybe ms/PositiveInt]]
   [:run_method     {:optional true} [:maybe [:or :keyword :string]]]
   [:status         {:optional true} [:maybe [:or :keyword :string]]]
   [:is_active      {:optional true} [:maybe :boolean]]
   [:start_time     {:optional true} [:maybe ms/TemporalInstant]]
   [:end_time       {:optional true} [:maybe ms/TemporalInstant]]
   [:message        {:optional true} [:maybe :string]]
   [:created_at     {:optional true} [:maybe ms/TemporalInstant]]
   [:updated_at     {:optional true} [:maybe ms/TemporalInstant]]
   [:last_heartbeat {:optional true} [:maybe ms/TemporalInstant]]
   [:job_name       {:optional true} [:maybe :string]]
   [:job_entity_id  {:optional true} [:maybe ms/NanoIdString]]])

(mr/def ::transform-job-transform-tag.row
  "Every column of a TransformJobTransformTag, with its default if it has one. The schemas of a
  TransformJobTransformTag select theirs from it and say which they require."
  [:map {:closed true}
   [:job_id    [:maybe ms/PositiveInt]]
   [:tag_id    ::lib.schema.id/transform-tag]
   [:entity_id [:maybe ms/NanoIdString]]
   [:position  ms/IntGreaterThanOrEqualToZero]
   [:id        ms/PositiveInt]])

(mr/def ::transform-job-transform-tag
  "A TransformJobTransformTag as selected from the app DB: every column of `:transform_job_transform_tag`."
  [:require-only ::transform-job-transform-tag.row [:id]])

(mr/def ::transform-job-transform-tag.update
  "What an update (or insert) of a TransformJobTransformTag accepts: every column of `:transform_job_transform_tag` except `id`, all optional."
  [:partial
   [:select-keys ::transform-job-transform-tag.row
    [:job_id :tag_id :entity_id :position]]
   []])

(mr/def ::transform-job-transform-tag.create
  "What creating a TransformJobTransformTag takes: its TransformJob, its TransformTag and its position, and for an import its entity id."
  [:partial
   [:select-keys ::transform-job-transform-tag.row
    [:job_id :tag_id :position :entity_id]]
   [:job_id :tag_id :position]])

(mr/def ::transform-run
  "A TransformRun as selected from the app DB: every column of `:transform_run`."
  [:merge
   ::transform-run.update
   [:map {:closed true}
    [:id                         ms/PositiveInt]]])

(mr/def ::transform-run.update
  "What an update (or insert) of a TransformRun accepts: every column of `:transform_run` except `id`, all optional."
  [:map {:closed true}
   [:transform_id               {:optional true} [:maybe ::lib.schema.id/transform]]
   [:run_method                 {:optional true} [:maybe [:or :keyword :string]]]
   [:status                     {:optional true} [:maybe [:or :keyword :string]]]
   [:is_active                  {:optional true} [:maybe :boolean]]
   [:start_time                 {:optional true} [:maybe ms/TemporalInstant]]
   [:end_time                   {:optional true} [:maybe ms/TemporalInstant]]
   [:message                    {:optional true} [:maybe :string]]
   [:user_id                    {:optional true} [:maybe ::lib.schema.id/user]]
   [:transform_name             {:optional true} [:maybe :string]]
   [:transform_entity_id        {:optional true} [:maybe ms/NanoIdString]]
   [:checkpoint_filter_field_id {:optional true} [:maybe ::lib.schema.id/field]]
   [:checkpoint_lo_value        {:optional true} [:maybe :string]]
   [:checkpoint_hi_value        {:optional true} [:maybe :string]]
   [:metered_as                 {:optional true} [:maybe :string]]
   [:last_heartbeat             {:optional true} [:maybe ms/TemporalInstant]]
   [:job_run_id                 {:optional true} [:maybe ms/PositiveInt]]
   [:dag_run_id                 {:optional true} [:maybe ms/PositiveInt]]])

(mr/def ::transform-run-cancelation
  "A TransformRunCancelation as selected from the app DB: every column of `:transform_run_cancelation`."
  [:merge
   ::transform-run-cancelation.update
   [:map {:closed true}]])

(mr/def ::transform-run-cancelation.update
  "What an update (or insert) of a TransformRunCancelation accepts: every column of `:transform_run_cancelation` except `id`, all optional."
  [:map {:closed true}
   [:run_id {:optional true} [:maybe ms/PositiveInt]]
   [:time   {:optional true} [:maybe ms/TemporalInstant]]])

(mr/def ::transform-tag.row
  "Every column of a TransformTag, with its default if it has one. The schemas of a TransformTag select theirs from
  it and say which they require."
  [:map {:closed true}
   [:id            ms/PositiveInt]
   [:name          [:or :string mu/localized-string-schema]]
   [:entity_id     ms/NanoIdString]
   [:created_at    [:maybe ms/TemporalInstant]]
   [:updated_at    [:maybe ms/TemporalInstant]]
   [:built_in_type [:maybe [:string {:decode/normalize lib.schema.common/normalize-string-key}]]]])

(mr/def ::transform-tag
  "A TransformTag as selected from the app DB: every column of `:transform_tag`."
  [:require-only ::transform-tag.row [:id]])

(mr/def ::transform-tag.update
  "What an update of a TransformTag takes: its `:id` and the columns to change, every column of `:transform_tag`."
  [:partial
   [:select-keys ::transform-tag.row
    [:id :name :entity_id :created_at :updated_at :built_in_type]]
   [:id]])

(mr/def ::transform-tag.create
  "What creating a TransformTag takes: its name, and for an import its entity id and built-in type."
  [:partial
   [:select-keys ::transform-tag.row
    [:name :entity_id :built_in_type]]
   [:name]])

(mr/def ::transform-transform-tag.row
  "Every column of a TransformTransformTag, with its default if it has one. The schemas of a TransformTransformTag
  select theirs from it and say which they require."
  [:map {:closed true}
   [:transform_id [:maybe ::lib.schema.id/transform]]
   [:tag_id       ::lib.schema.id/transform-tag]
   [:entity_id    [:maybe ms/NanoIdString]]
   [:position     ms/IntGreaterThanOrEqualToZero]
   [:id           ms/PositiveInt]])

(mr/def ::transform-transform-tag
  "A TransformTransformTag as selected from the app DB: every column of `:transform_transform_tag`."
  [:require-only ::transform-transform-tag.row [:id]])

(mr/def ::transform-transform-tag.update
  "What an update (or insert) of a TransformTransformTag accepts: every column of `:transform_transform_tag` except `id`, all optional."
  [:partial
   [:select-keys ::transform-transform-tag.row
    [:transform_id :tag_id :entity_id :position]]
   []])

(mr/def ::transform-transform-tag.create
  "What creating a TransformTransformTag takes: its Transform, its TransformTag and its position, and for an import its entity id."
  [:partial
   [:select-keys ::transform-transform-tag.row
    [:transform_id :tag_id :position :entity_id]]
   [:transform_id :tag_id :position]])

(mr/def ::coordinated-run-model
  "A model that tracks a coordinated run."
  [:enum :model/TransformJobRun :model/TransformDagRun])

(mr/def ::transform-plan
  "An execution plan: the Transforms in execution order, and the dependencies they were ordered by."
  [:map {:closed true}
   [:order [:sequential ::transform]]
   [:deps  [:map-of ::lib.schema.id/transform [:set ::lib.schema.id/transform]]]])

(mr/def ::promise
  "A promise."
  (ms/InstanceOfClass clojure.lang.IPending))

(mr/def ::transform.create
  "What creating a Transform takes: its name, source and target, and optionally its owner, creator, Collection and run
  trigger, and for an import its entity id and the Database of a source that names none."
  [:merge
   [:partial
    [:select-keys ::transform.row
     [:name :source :target :description :entity_id :created_at :updated_at :creator_id :source_database_id
      :collection_id :owner_user_id :owner_email]]
    [:name :source :target]]
   [:map {:closed true}
    [:tag_ids     {:optional true} [:maybe [:sequential ::lib.schema.id/transform-tag]]]
    [:run_trigger {:optional true} [:maybe ::run-trigger]]]])

(mr/def ::transform-run.presented
  "A TransformRun prepared for an API response: its timestamps are ISO strings in UTC."
  [:merge
   ::transform-run
   [:map {:closed true}
    [:start_time {:optional true} [:maybe :string]]
    [:end_time   {:optional true} [:maybe :string]]]])

(mr/def ::execute-options
  "The options of `transforms.i/execute!`."
  [:map {:closed true}
   [:run-method    {:optional true} [:maybe [:enum :manual :cron]]]
   [:on-start      {:optional true} [:maybe [:=> [:cat ms/PositiveInt] :nil]]]
   [:user-id       {:optional true} [:maybe ::lib.schema.id/user]]
   [:parent-run    {:optional true} [:maybe [:tuple [:enum :job :dag] ms/PositiveInt]]]
   [:start-promise {:optional true} [:maybe ::promise]]])

(mr/def ::run-summary
  "A root run of the paged run listing: a job run, a manual DAG run, or a standalone transform run."
  [:map {:closed true}
   [:run_type        (ms/enum-decode-keyword [:job :dag :transform])]
   [:id              ms/PositiveInt]
   [:entity_id       [:maybe ms/PositiveInt]]
   [:entity_name     [:maybe :string]]
   [:direction       [:maybe (ms/enum-decode-keyword [:upstream :downstream])]]
   [:transform_count [:maybe :int]]
   [:run_method      [:maybe (ms/enum-decode-keyword [:manual :cron])]]
   [:status          (ms/enum-decode-keyword [:started :succeeded :failed :timeout :canceled :canceling])]
   [:is_active       [:maybe :boolean]]
   [:start_time      [:maybe ms/TemporalInstant]]
   [:end_time        {:optional true} [:maybe ms/TemporalInstant]]
   [:message         [:maybe :string]]
   [:user_id         [:maybe ::lib.schema.id/user]]])

(mr/def ::external-transform
  "A Transform as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   [:merge
    [:require-only
     [:select-keys ::transform.row
      [:name :description :entity_id :owner_email :owner_user_id :collection_id :source_database_id :source
       :target]]
     [:entity_id :name :source :target]]
    [:map {:closed true}
     [:creator_id [:and {:default config/internal-mb-user-email} ::lib.schema.id/user]]
     [:serdes/meta {:optional true} ::models.schema/external-meta]
     [:tags {:optional true} [:maybe [:sequential [:ref ::external-transform-transform-tag]]]]
     [:indexes {:optional true} [:maybe [:sequential [:ref ::indexes.schema/external-table-index]]]]]]])

(mr/def ::external-transform-transform-tag
  "A TransformTransformTag as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:require-only
     [:select-keys ::transform-transform-tag.row [:entity_id :position :tag_id]]
     [:tag_id :position]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

(mr/def ::external-transform-job
  "A TransformJob as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:require-only
     [:select-keys ::transform-job.row
      [:entity_id :built_in_type :schedule :ui_display_type :name :description]]
     [:entity_id :name :schedule :ui_display_type]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]
     [:job_tags {:optional true} [:maybe [:sequential [:ref ::external-transform-job-transform-tag]]]]]]])

(mr/def ::external-transform-job-transform-tag
  "A TransformJobTransformTag as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:require-only
     [:select-keys ::transform-job-transform-tag.row [:entity_id :position :tag_id]]
     [:tag_id :position]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

(mr/def ::external-transform-tag
  "A TransformTag as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:require-only
     [:select-keys ::transform-tag.row [:entity_id :built_in_type :name]]
     [:entity_id :name]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])
