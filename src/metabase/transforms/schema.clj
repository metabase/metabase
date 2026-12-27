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
  still writes it, without the keys of a Python source."
  [:map {:closed true, :decode/normalize #(cond-> % (map? %) (dissoc :body :source-database :source-tables))}
   [:type {:decode/normalize lib.schema.common/normalize-keyword} [:= :query]]
   [:query ::lib-be.schema/maybe-legacy-query]
   [:source-incremental-strategy {:optional true} ::source-incremental-strategy]])

(mr/def ::python-source
  "The `:source` of a Python transform: its script and the tables it reads, without the `:query` of a query source."
  [:map {:closed true, :decode/normalize #(cond-> % (map? %) (dissoc :query))}
   [:source-database {:optional true} [:maybe ::lib.schema.id/database-or-older-export-id]]
   ;; NB: if source is checkpoint, only one table allowed
   [:source-tables   {:decode/normalize #(cond-> % (and (map? %) (every? (some-fn int? map?) (vals %))) (-> (update-keys name) transforms-base.u/source-tables-map->vec))}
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

(def ^:private transform-properties
  "The schema of each property of a Transform, with the keys that hydration and serialization add."
  {:id                    ::lib.schema.id/transform
   :name                  :string
   :description           :string
   :source                ::transform.source
   :target                ::transform.target
   :entity_id             ms/NanoIdString
   :created_at            ms/TemporalInstant
   :updated_at            ms/TemporalInstant
   :source_type           [:or :keyword :string]
   :creator_id            ::models.schema/creator-id
   :source_database_id    ::lib.schema.id/database
   :collection_id         ::lib.schema.id/collection
   :owner_user_id         ::lib.schema.id/user
   :owner_email           :string
   :target_db_id          ::lib.schema.id/database
   :last_checkpoint_value :string
   :target_table_id       ::lib.schema.id/table
   :table_dependencies    [:sequential ::transform.table-dependency]
   :run_trigger           ::run-trigger
   :creator               :metabase.users.schema/user
   :table                 [:ref :metabase.warehouse-schema.schema/table]
   :last_run              ::transform-run
   :collection            :metabase.collections.schema/collection-or-root
   :owner                 ::transform.owner
   :target_replacement    [:map {:closed true} [:schema [:maybe :string]] [:name :string]]
   :can_read              :boolean
   :can_write             :boolean
   :can_query             :boolean
   :can_run               :boolean
   :tag_ids               [:sequential ::lib.schema.id/transform-tag]
   :source_readable       :boolean
   :requestable_indexes   ::requestable-indexes
   :serdes/meta           ::models.schema/external-meta
   :tags                  [:sequential {:default []} [:ref ::external-transform-transform-tag]]
   :indexes               [:sequential {:default []} [:ref ::indexes.schema/external-table-index]]})

(mr/def ::transform
  "A Transform as selected from the app DB: every column of `:transform`, plus what callers hydrate onto it or add for
  an API response."
  (mu/map-of
   transform-properties
   {:required         [:id]
    :optional         [:name :description :source :target :entity_id :created_at :updated_at :source_type :creator_id
                       :source_database_id :collection_id :owner_user_id :owner_email :target_db_id
                       :last_checkpoint_value :target_table_id :table_dependencies :run_trigger :creator :table
                       :last_run :collection :owner :tag_ids :requestable_indexes :target_replacement]
    :optional-not-nil [:can_read :can_write :can_query :can_run :source_readable]}))

(mr/def ::run-trigger
  "What starts a Transform run: nothing, or the global schedule."
  (ms/enum-decode-keyword [:none :global-schedule]))

(mr/def ::transform.update
  "What an update of a Transform takes: its `:id` and the columns to change, every column of `:transform` and `:run_trigger`, which the model's hooks consume."
  (mu/map-of
   transform-properties
   {:required [:id]
    :optional [:name :description :source :target :entity_id :created_at :updated_at :source_type :creator_id
               :source_database_id :collection_id :owner_user_id :owner_email :target_db_id :last_checkpoint_value
               :target_table_id :table_dependencies :run_trigger]}))

(mr/def ::transform.update-with-tags
  "What the update of one Transform takes: the columns to change and the `:tag_ids` it has afterwards."
  [:merge
   (mut/dissoc ::transform.update :id)
   [:map {:closed true}
    [:tag_ids {:optional true} [:maybe [:sequential ::lib.schema.id/transform-tag]]]]])

(mr/def ::transform.revision
  "A Transform as a Revision stores it: its tracked columns."
  (mu/map-of
   transform-properties
   {:optional [:name :description :source :target :source_type :source_database_id :collection_id :owner_user_id
               :owner_email :target_db_id]}))

(mr/def ::transform.definition
  "What a Transform computes and where it writes, as a client writes it."
  [:map {:closed true}
   [:name        :string]
   [:description {:optional true} [:maybe :string]]
   [:source      ::transform-source]
   [:target      ::transform-target]])

(def ^:private transform-dag-run-properties
  "The schema of each property of a TransformDagRun."
  {:source_transform_id        ::lib.schema.id/transform
   :source_transform_name      :string
   :source_transform_entity_id ms/NanoIdString
   :direction                  [:or :keyword :string]
   :transform_count            :int
   :status                     [:or :keyword :string]
   :is_active                  :boolean
   :start_time                 ms/TemporalInstant
   :end_time                   ms/TemporalInstant
   :message                    :string
   :user_id                    ::lib.schema.id/user
   :last_heartbeat             ms/TemporalInstant
   :created_at                 ms/TemporalInstant
   :updated_at                 ms/TemporalInstant
   :id                         ms/PositiveInt})

(mr/def ::transform-dag-run
  "A TransformDagRun as selected from the app DB: every column of `:transform_dag_run`."
  (mu/map-of
   transform-dag-run-properties
   {:required [:id]
    :optional [:source_transform_id :source_transform_name :source_transform_entity_id :direction :transform_count
               :status :is_active :start_time :end_time :message :user_id :last_heartbeat :created_at :updated_at]}))

(mr/def ::transform-dag-run.update
  "What an update (or insert) of a TransformDagRun accepts: every column of `:transform_dag_run` except `id`, all optional."
  (mu/map-of
   transform-dag-run-properties
   {:optional [:source_transform_id :source_transform_name :source_transform_entity_id :direction :transform_count
               :status :is_active :start_time :end_time :message :user_id :last_heartbeat :created_at :updated_at]}))

(def ^:private transform-job-properties
  "The schema of each property of a TransformJob, with the keys that hydration and serialization add."
  {:id              ms/PositiveInt
   :name            [:or :string mu/localized-string-schema]
   :description     [:or :string mu/localized-string-schema]
   :schedule        ::transform-job.schedule
   :entity_id       ms/NanoIdString
   :created_at      ms/TemporalInstant
   :updated_at      ms/TemporalInstant
   :built_in_type   [:string {:decode/normalize lib.schema.common/normalize-string-key}]
   :ui_display_type [:schema {:default :cron/raw} ::lib.schema.common/keyword]
   :active          :boolean
   :tag_ids         [:sequential ms/PositiveInt]
   :serdes/meta     ::models.schema/external-meta
   :job_tags        [:sequential {:default []} [:ref ::external-transform-job-transform-tag]]})

(mr/def ::transform-job
  "A TransformJob as selected from the app DB: every column of `:transform_job`."
  (mu/map-of
   transform-job-properties
   {:required [:id]
    :optional [:name :description :schedule :entity_id :created_at :updated_at :built_in_type :ui_display_type
               :active]}))

(mr/def ::transform-job.schedule
  "The `:schedule` column of a TransformJob: a Quartz cron expression."
  u.cron/CronScheduleString)

(mr/def ::transform-job.update
  "What an update of a TransformJob takes: its `:id` and the columns to change, every column of `:transform_job`."
  ::transform-job)

(mr/def ::transform-job.update-with-tags
  "What the update of one TransformJob takes: the columns to change and the `:tag_ids` the job has afterwards."
  [:merge
   (mut/dissoc ::transform-job.update :id)
   [:map {:closed true}
    [:tag_ids {:optional true} [:sequential ms/PositiveInt]]]])

(mr/def ::transform-job.create
  "What creating a TransformJob takes: its name and schedule, and optionally its description and display type, and for
  an import its entity id and built-in type."
  (mu/map-of
   (assoc transform-job-properties :built_in_type :string)
   {:required         [:name :schedule]
    :optional         [:description :entity_id :built_in_type :ui_display_type]
    :optional-not-nil [:tag_ids]}))

(def ^:private transform-job-run-properties
  "The schema of each property of a TransformJobRun."
  {:job_id         ms/PositiveInt
   :run_method     [:or :keyword :string]
   :status         [:or :keyword :string]
   :is_active      :boolean
   :start_time     ms/TemporalInstant
   :end_time       ms/TemporalInstant
   :message        :string
   :created_at     ms/TemporalInstant
   :updated_at     ms/TemporalInstant
   :last_heartbeat ms/TemporalInstant
   :job_name       :string
   :job_entity_id  ms/NanoIdString
   :id             ms/PositiveInt})

(mr/def ::transform-job-run
  "A TransformJobRun as selected from the app DB: every column of `:transform_job_run`."
  (mu/map-of
   transform-job-run-properties
   {:required [:id]
    :optional [:job_id :run_method :status :is_active :start_time :end_time :message :created_at :updated_at
               :last_heartbeat :job_name :job_entity_id]}))

(mr/def ::transform-job-run.update
  "What an update (or insert) of a TransformJobRun accepts: every column of `:transform_job_run` except `id`, all optional."
  (mu/map-of
   transform-job-run-properties
   {:optional [:job_id :run_method :status :is_active :start_time :end_time :message :created_at :updated_at
               :last_heartbeat :job_name :job_entity_id]}))

(def ^:private transform-job-transform-tag-properties
  "The schema of each property of a TransformJobTransformTag, with the keys that hydration and serialization add."
  {:job_id      ms/PositiveInt
   :tag_id      ::lib.schema.id/transform-tag
   :entity_id   ms/NanoIdString
   :position    :int
   :id          ms/PositiveInt
   :serdes/meta ::models.schema/external-meta})

(mr/def ::transform-job-transform-tag
  "A TransformJobTransformTag as selected from the app DB: every column of `:transform_job_transform_tag`."
  (mu/map-of
   transform-job-transform-tag-properties
   {:required [:id]
    :optional [:job_id :tag_id :entity_id :position]}))

(mr/def ::transform-job-transform-tag.update
  "What an update (or insert) of a TransformJobTransformTag accepts: every column of `:transform_job_transform_tag` except `id`, all optional."
  (mu/map-of
   transform-job-transform-tag-properties
   {:optional [:job_id :tag_id :entity_id :position]}))

(mr/def ::transform-job-transform-tag.create
  "What creating a TransformJobTransformTag takes: its TransformJob, its TransformTag and its position, and for an import its entity id."
  (mu/map-of
   (assoc transform-job-transform-tag-properties :position ms/IntGreaterThanOrEqualToZero)
   {:required [:job_id :tag_id :position]
    :optional [:entity_id]}))

(def ^:private transform-run-properties
  "The schema of each property of a TransformRun."
  {:transform_id               ::lib.schema.id/transform
   :run_method                 [:or :keyword :string]
   :status                     [:or :keyword :string]
   :is_active                  :boolean
   :start_time                 ms/TemporalInstant
   :end_time                   ms/TemporalInstant
   :message                    :string
   :user_id                    ::lib.schema.id/user
   :transform_name             :string
   :transform_entity_id        ms/NanoIdString
   :checkpoint_filter_field_id ::lib.schema.id/field
   :checkpoint_lo_value        :string
   :checkpoint_hi_value        :string
   :metered_as                 :string
   :last_heartbeat             ms/TemporalInstant
   :job_run_id                 ms/PositiveInt
   :dag_run_id                 ms/PositiveInt
   :id                         ms/PositiveInt})

(mr/def ::transform-run
  "A TransformRun as selected from the app DB: every column of `:transform_run`."
  (mu/map-of
   transform-run-properties
   {:required [:id]
    :optional [:transform_id :run_method :status :is_active :start_time :end_time :message :user_id
               :transform_name :transform_entity_id :checkpoint_filter_field_id :checkpoint_lo_value
               :checkpoint_hi_value :metered_as :last_heartbeat :job_run_id :dag_run_id]}))

(mr/def ::transform-run.update
  "What an update (or insert) of a TransformRun accepts: every column of `:transform_run` except `id`, all optional."
  (mu/map-of
   transform-run-properties
   {:optional [:transform_id :run_method :status :is_active :start_time :end_time :message :user_id
               :transform_name :transform_entity_id :checkpoint_filter_field_id :checkpoint_lo_value
               :checkpoint_hi_value :metered_as :last_heartbeat :job_run_id :dag_run_id]}))

(def ^:private transform-run-cancelation-properties
  "The schema of each property of a TransformRunCancelation."
  {:run_id ms/PositiveInt
   :time   ms/TemporalInstant})

(mr/def ::transform-run-cancelation
  "A TransformRunCancelation as selected from the app DB: every column of `:transform_run_cancelation`."
  (mu/map-of
   transform-run-cancelation-properties
   {:optional [:run_id :time]}))

(mr/def ::transform-run-cancelation.update
  "What an update (or insert) of a TransformRunCancelation accepts: every column of `:transform_run_cancelation` except `id`, all optional."
  ::transform-run-cancelation)

(def ^:private transform-tag-properties
  "The schema of each property of a TransformTag, with the keys that hydration and serialization add."
  {:id            ms/PositiveInt
   :name          [:or :string mu/localized-string-schema]
   :entity_id     ms/NanoIdString
   :created_at    ms/TemporalInstant
   :updated_at    ms/TemporalInstant
   :built_in_type [:string {:decode/normalize lib.schema.common/normalize-string-key}]
   :serdes/meta   ::models.schema/external-meta})

(mr/def ::transform-tag
  "A TransformTag as selected from the app DB: every column of `:transform_tag`."
  (mu/map-of
   transform-tag-properties
   {:required [:id]
    :optional [:name :entity_id :created_at :updated_at :built_in_type]}))

(mr/def ::transform-tag.update
  "What an update of a TransformTag takes: its `:id` and the columns to change, every column of `:transform_tag`."
  ::transform-tag)

(mr/def ::transform-tag.create
  "What creating a TransformTag takes: its name, and for an import its entity id and built-in type."
  (mu/map-of
   (assoc transform-tag-properties
          :name          :string
          :built_in_type :string)
   {:required [:name]
    :optional [:entity_id :built_in_type]}))

(def ^:private transform-transform-tag-properties
  "The schema of each property of a TransformTransformTag, with the keys that hydration and serialization add."
  {:transform_id ::lib.schema.id/transform
   :tag_id       ::lib.schema.id/transform-tag
   :entity_id    ms/NanoIdString
   :position     :int
   :id           ms/PositiveInt
   :serdes/meta  ::models.schema/external-meta})

(mr/def ::transform-transform-tag
  "A TransformTransformTag as selected from the app DB: every column of `:transform_transform_tag`."
  (mu/map-of
   transform-transform-tag-properties
   {:required [:id]
    :optional [:transform_id :tag_id :entity_id :position]}))

(mr/def ::transform-transform-tag.update
  "What an update (or insert) of a TransformTransformTag accepts: every column of `:transform_transform_tag` except `id`, all optional."
  (mu/map-of
   transform-transform-tag-properties
   {:optional [:transform_id :tag_id :entity_id :position]}))

(mr/def ::transform-transform-tag.create
  "What creating a TransformTransformTag takes: its Transform, its TransformTag and its position, and for an import its entity id."
  (mu/map-of
   (assoc transform-transform-tag-properties :position ms/IntGreaterThanOrEqualToZero)
   {:required [:transform_id :tag_id :position]
    :optional [:entity_id]}))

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
  (mu/map-of
   transform-properties
   {:required [:name :source :target]
    :optional [:description :entity_id :created_at :updated_at :creator_id :source_database_id :collection_id
               :owner_user_id :owner_email :run_trigger :tag_ids]}))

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

(defn- add-source-table-names
  "The serialized `source-table` with the Database, schema and name that its `table_id` refers to when it has none."
  [{:keys [table table_id] :as source-table}]
  (if (and (nil? table) (sequential? table_id) (= 3 (count table_id)))
    (merge (zipmap [:database_id :schema :table] table_id) source-table)
    source-table))

(defn- add-derived-values
  "The serialized `transform` with what an import or export derives from its source: its `source_database_id`, the
  Database of its target, that of the query of a query transform, and the names of its source tables."
  [{:keys [source target] :as transform}]
  (if-not (and (map? source) (map? target))
    transform
    (let [{:keys [query source-database source-tables]} source
          database-name                                 #(when (string? %) %)
          query-database                                (database-name (:database query))
          database                                      (or query-database (database-name source-database))]
      (cond-> (assoc-in transform [:target :database] (or query-database (:database target)))
        database                    (assoc :source_database_id database)
        (sequential? source-tables) (update-in [:source :source-tables] (partial mapv add-source-table-names))))))

(mr/def ::external-transform
  "A Transform as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib-be.schema/external-registry}
   [:merge
    [:map {:closed true, :decode/normalize {:leave add-derived-values}}]
    (mu/map-of
     (assoc transform-properties :creator_id [:schema {:default config/internal-mb-user-email} ::lib.schema.id/user])
     {:required [:name :source :target :entity_id :creator_id :tags :indexes]
      :optional [:description :source_database_id :collection_id :owner_user_id :owner_email :serdes/meta]})]])

(mr/def ::external-transform-transform-tag
  "A TransformTransformTag as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   (mu/map-of
    (assoc transform-transform-tag-properties :entity_id ::models.schema/external-child-entity-id)
    {:required [:tag_id :position :entity_id]
     :optional [:serdes/meta]})])

(mr/def ::external-transform-job
  "A TransformJob as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   (mu/map-of
    transform-job-properties
    {:required [:name :schedule :entity_id :ui_display_type :job_tags]
     :optional [:description :built_in_type :serdes/meta]})])

(mr/def ::external-transform-job-transform-tag
  "A TransformJobTransformTag as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   (mu/map-of
    (assoc transform-job-transform-tag-properties :entity_id ::models.schema/external-child-entity-id)
    {:required [:tag_id :position :entity_id]
     :optional [:serdes/meta]})])

(mr/def ::external-transform-tag
  "A TransformTag as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   (mu/map-of
    transform-tag-properties
    {:required [:name :entity_id]
     :optional [:built_in_type :serdes/meta]})])
