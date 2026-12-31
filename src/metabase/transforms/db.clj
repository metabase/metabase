(ns ^{:instrument/args true} metabase.transforms.db
  "Application database queries for the transforms module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for model definitions, hydration methods,
  and transactions."
  (:require
   [malli.core :as mc]
   [malli.transform :as mtx]
   [malli.util :as mut]
   [medley.core :as m]
   [metabase.app-db.core :as mdb]
   [metabase.collections.listing :as collections.listing]
   [metabase.collections.models.collection.root :as collection.root]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.permissions.core :as perms]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.schema :as remote-sync.schema]
   [metabase.run-tracking.core :as rt]
   [metabase.transforms.feature-gating :as transforms.gating]
   [metabase.transforms.schema :as transforms.schema]
   [metabase.util :as u]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2])
  (:import
   (java.time OffsetDateTime)))

(defn- no-active-run-clause
  "Honey SQL clause matching TransformRunCancelation rows whose run is no longer active."
  []
  [:not [:exists ^:allow-subquery
         {:select [1]
          :from   [[(t2/table-name :model/TransformRun) :wr]]
          :where  [:and
                   [:= :wr.id (u/qualified-key (t2/table-name :model/TransformRunCancelation) :run_id)]
                   :wr.is_active]}]])

;;; ------------------------------------------------ Transform ------------------------------------------------

(mu/defn synced-transforms-clause :- [:fn vector?]
  "The clause over the Transform table selecting the transforms remote sync syncs: all while transforms sync, else none."
  [_alias :- :keyword
   opts   :- ::remote-sync.schema/synced-filter-opts]
  [:= 1 (if (:transforms-synced? opts) 1 0)])

(mu/defn synced-transform-tags-clause :- [:fn vector?]
  "The clause over the TransformTag table aliased `alias` selecting the tags remote sync syncs: while transforms sync,
  all but the built-in ones, else none."
  [alias :- :keyword
   opts  :- ::remote-sync.schema/synced-filter-opts]
  (if (:transforms-synced? opts)
    [:= (u/qualified-key alias :built_in_type) nil]
    [:= 1 0]))

(mu/defn tag-entity-ids :- [:set :string]
  "Those of the `entity-ids` some TransformTag has."
  [entity-ids :- [:sequential :string]]
  (set (t2/select-fn-set :entity_id :model/TransformTag :entity_id [:in entity-ids])))

(mu/defn built-in-transform-tags-clause :- [:fn vector?]
  "The clause over the TransformTag table aliased `alias` selecting the built-in tags every instance has."
  [alias :- :keyword]
  [:not= (u/qualified-key alias :built_in_type) nil])

(mu/defn synced-transform-transform-tags-clause :- [:fn vector?]
  "The clause over the TransformTransformTag table aliased `alias` selecting the tags of synced transforms."
  [alias :- :keyword
   opts  :- ::remote-sync.schema/synced-filter-opts]
  (remote-sync/synced-fk-clause alias :transform_id :model/Transform opts))

(mu/defn transform
  "The Transform with `transform-id`, or nil."
  [transform-id :- ::lib.schema.id/transform]
  (t2/select-one :model/Transform :id transform-id))

(mu/defn transform-in-other-worktree? :- :boolean
  "Whether the Transform with `id` belongs to a remote sync worktree other than the one with `worktree-id`."
  [id          :- ::lib.schema.id/transform
   worktree-id :- ms/PositiveInt]
  (mdb/with-all-worktrees-scope
    (t2/exists? :model/Transform :id id :worktree_id [:not= worktree-id])))

(mu/defn transforms-by-ids
  "A map from id to the Transform for each of `ids` that exists."
  [ids :- [:sequential ::lib.schema.id/transform]]
  (mdb/select-batched-map #(t2/select-pk->fn identity :model/Transform :id [:in %]) ids))

(mu/defn transforms
  "The Transforms with `transform-ids`."
  [transform-ids :- [:or [:set ::lib.schema.id/transform] [:sequential ::lib.schema.id/transform]]]
  (mdb/select-batched #(t2/select :model/Transform :id [:in %]) transform-ids))

(mu/defn transforms-of-source-types
  "The Transforms whose source type is one of `source-types`, optionally narrowed to `database-id`, ordered by ID."
  [source-types :- [:set :string]
   database-id  :- [:maybe ::lib.schema.id/database]]
  (t2/select :model/Transform {:where    [:and
                                          [:in :source_type source-types]
                                          (when database-id [:= :source_database_id database-id])]
                               :order-by [[:id :asc]]}))

(mu/defn transform-dependency-rows
  "The ID, target, target Table ID, target Database ID, creation time, and table dependencies of every
  Transform."
  []
  (t2/select [:model/Transform :id :target :target_table_id :target_db_id :created_at :table_dependencies]))

(mu/defn transform-snapshot
  "The name, entity ID, and source type of the Transform with `transform-id`."
  [transform-id :- ::lib.schema.id/transform]
  (t2/select-one [:model/Transform :name :entity_id :source_type] :id transform-id))

(mu/defn transform-summaries-by-id
  "A map of ID to the ID, name, and Collection ID of the Transforms with `transform-ids`."
  [transform-ids :- [:set ::lib.schema.id/transform]]
  (mdb/select-batched-map #(t2/select-pk->fn identity [:model/Transform :id :name :collection_id] :id [:in %])
                          transform-ids))

(mu/defn transform-names-by-id
  "A map of ID to name for the Transforms with `transform-ids`."
  [transform-ids :- [:sequential ::lib.schema.id/transform]]
  (mdb/select-batched-map #(t2/select-pk->fn :name :model/Transform :id [:in %]) transform-ids))

(mu/defn transform-last-checkpoint-values :- [:map-of ::lib.schema.id/transform [:maybe :string]]
  "The last checkpoint value of each of the Transforms with `transform-ids`, by id."
  [transform-ids :- [:sequential ::lib.schema.id/transform]]
  (mdb/select-batched-map #(t2/select-pk->fn :last_checkpoint_value [:model/Transform :id :last_checkpoint_value]
                                             :id [:in %])
                          transform-ids))

(mu/defn transform-targets
  "The id, target, and target Database id of every Transform."
  []
  (t2/select [:model/Transform :id :target :target_db_id]))

(mu/defn insert-transforms! :- [:sequential ::transforms.schema/transform]
  "Insert the Transform `rows` and return the new instances."
  [rows :- [:sequential {:min 1} ::transforms.schema/transform.create]]
  (mdb/insert-returning-instances! :model/Transform rows))

(mu/defn update-transforms! :- :nil
  "Apply to the Transform rows their changes in `updates`, each the `:id` of a row and the columns to change."
  [updates :- [:sequential ::transforms.schema/transform.update]]
  (mdb/update-grouped! :model/Transform updates))

(mu/defn transform-ids-for-source-databases :- [:sequential ::lib.schema.id/transform]
  "The ids of the Transforms reading from the Databases with `database-ids`."
  [database-ids :- [:sequential {:min 1} ::lib.schema.id/database]]
  (mdb/select-batched #(t2/select-pks-vec :model/Transform :source_database_id [:in %]) database-ids))

(mu/defn transforms-in-collections
  "The Transforms in the Collections with `collection-ids`."
  [collection-ids :- [:sequential {:min 1} ::lib.schema.id/collection]]
  (mdb/select-batched #(t2/select :model/Transform :collection_id [:in %]) collection-ids))

(mu/defn collections-by-ids
  "The Collections with `collection-ids`."
  [collection-ids :- [:sequential {:min 1} ::lib.schema.id/collection]]
  (mdb/select-batched #(t2/select :model/Collection :id [:in %]) collection-ids))

;;; ---------------------------------------------- Transform tags ----------------------------------------------

(mu/defn tag
  "The TransformTag with `tag-id`, or nil."
  [tag-id :- ms/PositiveInt]
  (t2/select-one :model/TransformTag :id tag-id))

(mu/defn existing-tag-ids
  "The subset of `tag-ids` that exist."
  [tag-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched-set #(t2/select-fn-set :id :model/TransformTag :id [:in %]) tag-ids))

(mu/defn tag-names-to-ids :- [:map-of :string ms/PositiveInt]
  "The map from the stored name of every TransformTag to its id, as the unique index on the name sees it, not as a
  built-in tag translates it on its way out."
  []
  (into {}
        (map (juxt :name :id))
        (t2/query {:select [:id :name]
                   :from   [(t2/table-name :model/TransformTag)]})))

(mu/defn built-in-value-clause :- [:fn vector?]
  "The expression that keeps `column`, a column of a TransformTag or TransformJob, of a custom row and gives a built-in
  row the value in `built-in-values`, a map from `built_in_type` to its translated value, the same expression for every
  row."
  [column          :- :keyword
   built-in-values :- [:map-of :string :string]]
  (into [:case]
        (concat (mapcat (fn [[built-in-type value]] [[:= :built_in_type built-in-type] value]) built-in-values)
                [:else column])))

(mu/defn transform-tag-links
  "The tag links of the Transforms with `transform-ids`, ordered by position."
  [transform-ids :- [:or [:set [:maybe ::lib.schema.id/transform]] [:sequential [:maybe ::lib.schema.id/transform]]]]
  (vec (sort-by :position (mdb/select-batched #(t2/select :model/TransformTransformTag :transform_id [:in %]
                                                          {:order-by [[:position :asc]]})
                                              transform-ids))))

(mu/defn transform-tag-links-for-tags
  "The tag ID and Transform ID of the tag links of the TransformTags with `tag-ids`."
  [tag-ids :- [:set ms/PositiveInt]]
  (mdb/select-batched #(t2/select [:model/TransformTransformTag :tag_id :transform_id] :tag_id [:in %]) tag-ids))

(mu/defn transform-ids-with-tags
  "The IDs of the Transforms tagged with one of `tag-ids`."
  [tag-ids :- [:or [:set ms/PositiveInt] [:sequential ms/PositiveInt]]]
  (mdb/select-batched-set #(t2/select-fn-set :transform_id :model/TransformTransformTag :tag_id [:in %])
                          tag-ids))

(defn- job-schedule-rows
  "Rows of Transform ID and the schedule of the TransformJobs that run it through a shared tag, narrowed
  by `where`."
  [where]
  (t2/select :model/TransformTransformTag
             {:select [:ttt.transform_id [:job.schedule :schedule]]
              :from   [[(t2/table-name :model/TransformTransformTag) :ttt]]
              :join   [[(t2/table-name :model/TransformJobTransformTag) :jtt] [:= :ttt.tag_id :jtt.tag_id]
                       [(t2/table-name :model/TransformJob) :job] [:= :jtt.job_id :job.id]]
              :where  where}))

(mu/defn active-job-schedules
  "Rows of Transform ID and the schedule of each active TransformJob that runs it through a shared tag,
  for every Transform such a job runs."
  []
  (job-schedule-rows [:= :job.active true]))

(mu/defn active-job-schedules-for-transforms
  "Rows of Transform ID and the schedule of each active TransformJob that runs it through a shared tag,
  for `transform-ids`."
  [transform-ids :- [:set ::lib.schema.id/transform]]
  (mdb/select-batched #(job-schedule-rows [:and
                                           [:in :ttt.transform_id %]
                                           [:= :job.active true]])
                      transform-ids))

(mu/defn insert-transform-tag-links! :- [:sequential (ms/InstanceOf :model/TransformTransformTag)]
  "Insert the TransformTransformTag `rows` and return the inserted instances in the order of `rows`."
  [rows :- [:sequential
            (mut/select-keys ::transforms.schema/transform-transform-tag.update [:transform_id :tag_id :entity_id :position])]]
  (mdb/insert-returning-instances! :model/TransformTransformTag (vec rows)))

(mu/defn update-transform-tag-link-positions!
  "Give the tag links between the Transform with `transform-id` and the tags in `positions`, a map from tag id to
  position, their positions in one statement."
  [transform-id :- ::lib.schema.id/transform
   positions    :- [:map-of {:min 1} ms/PositiveInt :int]]
  (t2/update! :model/TransformTransformTag
              :transform_id transform-id
              :tag_id       [:in (vec (keys positions))]
              {:position (into [:case]
                               (mapcat (fn [[tag-id position]]
                                         [[:= :tag_id tag-id] position]))
                               positions)})
  nil)

(mu/defn delete-transform-tag-links!
  "Delete the links between the Transform with `transform-id` and the tags with `tag-ids`."
  [transform-id :- ::lib.schema.id/transform
   tag-ids      :- [:set ms/PositiveInt]]
  (t2/delete! :model/TransformTransformTag :transform_id transform-id :tag_id [:in tag-ids]))

(mu/defn update-transform-tag-links-by-ids!
  "Apply `updates`, each the `:id` of a TransformTransformTag and the columns to change, with one update per distinct
  change and partition."
  [updates :- [:sequential [:merge
                            ::transforms.schema/transform-transform-tag.update
                            [:map {:closed true} [:id ms/PositiveInt]]]]]
  (mdb/update-grouped! :model/TransformTransformTag updates))

(mu/defn delete-transform-tag-links-by-ids! :- :int
  "Delete the TransformTransformTags with `ids`, returning the number deleted."
  [ids :- [:sequential ms/PositiveInt]]
  (mdb/sum-batched mdb/delete-partition-size #(t2/delete! :model/TransformTransformTag :id [:in %]) ids))

;;; ---------------------------------------------- Transform jobs ----------------------------------------------

(mu/defn job
  "The TransformJob with `job-id`, or nil."
  [job-id :- ms/PositiveInt]
  (t2/select-one :model/TransformJob :id job-id))

(mu/defn active-jobs
  "The active TransformJobs."
  []
  (t2/select :model/TransformJob :active true))

(mu/defn inactive-job-ids
  "The IDs of the inactive TransformJobs."
  []
  (t2/select-pks-set :model/TransformJob :active false))

(mu/defn insert-jobs! :- [:sequential ::transforms.schema/transform-job]
  "Insert the TransformJob `rows` and return the inserted instances."
  [rows :- [:sequential {:min 1} ::transforms.schema/transform-job.create]]
  (mdb/insert-returning-instances! :model/TransformJob rows))

(mu/defn update-jobs! :- :nil
  "Apply to the TransformJob rows their changes in `updates`, each the `:id` of a row and the columns to change."
  [updates :- [:sequential ::transforms.schema/transform-job.update]]
  (mdb/update-grouped! :model/TransformJob updates))

(mu/defn job-snapshot
  "The name, entity ID, and built-in type of the TransformJob with `job-id`."
  [job-id :- ms/PositiveInt]
  (t2/select-one [:model/TransformJob :name :entity_id :built_in_type] :id job-id))

(mu/defn job-names-by-id
  "A map of ID to name for the TransformJobs with `job-ids`."
  [job-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched-map #(t2/select-pk->fn :name :model/TransformJob :id [:in %]) job-ids))

(mu/defn flip-job-active! :- :int
  "Mark the TransformJob with `job-id`, which is not `active?` yet, `active?`, returning the number of rows updated."
  [job-id  :- ms/PositiveInt
   active? :- :boolean]
  (t2/update! :model/TransformJob {:id job-id, :active (not active?)} {:active active?}))

(mu/defn job-tag-ids
  "The IDs of the tags of the TransformJob with `job-id`."
  [job-id :- ms/PositiveInt]
  (t2/select-fn-set :tag_id :model/TransformJobTransformTag :job_id job-id))

(mu/defn job-tag-links
  "The tag links of the TransformJobs with `job-ids`, ordered by position."
  [job-ids :- [:or [:set ms/PositiveInt] [:sequential ms/PositiveInt]]]
  (vec (sort-by :position (mdb/select-batched #(t2/select :model/TransformJobTransformTag :job_id [:in %]
                                                          {:order-by [[:position :asc]]})
                                              job-ids))))

(mu/defn insert-job-tag-links! :- [:sequential (ms/InstanceOf :model/TransformJobTransformTag)]
  "Insert the TransformJobTransformTag `rows` and return the inserted instances in the order of `rows`."
  [rows :- [:sequential
            (mut/select-keys ::transforms.schema/transform-job-transform-tag.update [:job_id :tag_id :entity_id :position])]]
  (mdb/insert-returning-instances! :model/TransformJobTransformTag (vec rows)))

(mu/defn update-job-tag-link-positions!
  "Give the tag links between the TransformJob with `job-id` and the tags in `positions`, a map from tag id to
  position, their positions in one statement."
  [job-id    :- ms/PositiveInt
   positions :- [:map-of {:min 1} ms/PositiveInt :int]]
  (t2/update! :model/TransformJobTransformTag
              :job_id job-id
              :tag_id [:in (vec (keys positions))]
              {:position (into [:case]
                               (mapcat (fn [[tag-id position]]
                                         [[:= :tag_id tag-id] position]))
                               positions)})
  nil)

(mu/defn delete-job-tag-links!
  "Delete the links between the TransformJob with `job-id` and the tags with `tag-ids`."
  [job-id  :- ms/PositiveInt
   tag-ids :- [:set ms/PositiveInt]]
  (t2/delete! :model/TransformJobTransformTag :job_id job-id :tag_id [:in tag-ids]))

(mu/defn update-job-tag-links-by-ids!
  "Apply `updates`, each the `:id` of a TransformJobTransformTag and the columns to change, with one update per distinct
  change and partition."
  [updates :- [:sequential [:merge
                            ::transforms.schema/transform-job-transform-tag.update
                            [:map {:closed true} [:id ms/PositiveInt]]]]]
  (mdb/update-grouped! :model/TransformJobTransformTag updates))

(mu/defn delete-job-tag-links-by-ids! :- :int
  "Delete the TransformJobTransformTags with `ids`, returning the number deleted."
  [ids :- [:sequential ms/PositiveInt]]
  (mdb/sum-batched mdb/delete-partition-size #(t2/delete! :model/TransformJobTransformTag :id [:in %]) ids))

;;; ---------------------------------------------- Transform runs ----------------------------------------------

(mu/defn run
  "The TransformRun with `run-id`, or nil."
  [run-id :- ms/PositiveInt]
  (t2/select-one :model/TransformRun :id run-id))

(mu/defn runs
  "The TransformRuns with `run-ids`."
  [run-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/select :model/TransformRun :id [:in %]) run-ids))

(mu/defn runs-for-job-run
  "The TransformRuns of the TransformJobRun with `job-run-id`, oldest first."
  [job-run-id :- ms/PositiveInt]
  (t2/select :model/TransformRun {:where [:= :job_run_id job-run-id], :order-by [[:start_time :asc]]}))

(mu/defn runs-for-dag-run
  "The TransformRuns of the TransformDagRun with `dag-run-id`, oldest first."
  [dag-run-id :- ms/PositiveInt]
  (t2/select :model/TransformRun {:where [:= :dag_run_id dag-run-id], :order-by [[:start_time :asc]]}))

(defn- paged-runs-where
  "Builds a `:where` clause for the paged run listing from plain filter data. `started-at-start`/`started-at-end`
  and `ended-at-start`/`ended-at-end` are instant bounds (as returned by parsing a date-range string at the call
  site); either half of a pair may be nil."
  [{:keys [started-at-start started-at-end ended-at-start ended-at-end run-methods transform-ids
           transform-tag-ids statuses user-id]}]
  (let [where-cond (cond-> []
                     started-at-start (conj [:>= :start_time started-at-start])
                     started-at-end   (conj [:<  :start_time started-at-end])
                     ended-at-start   (conj [:>= :end_time ended-at-start])
                     ended-at-end     (conj [:<  :end_time ended-at-end])

                     (seq run-methods)
                     (conj [:in :run_method (set run-methods)])

                     (seq transform-ids)
                     (conj [:in :transform_id transform-ids])

                     (seq transform-tag-ids)
                     (conj [:in :transform_id ^:allow-subquery
                            {:select [:transform_id]
                             :from   [(t2/table-name :model/TransformTransformTag)]
                             :where  [:in :tag_id transform-tag-ids]}])

                     (seq statuses)
                     (conj [:in :status (set statuses)])

                     ;; optimization: is_active condition for started status
                     (and (= (first statuses) "started")
                          (nil? (next statuses)))
                     (conj [:= :is_active true])

                     (some? user-id)
                     (conj [:= :user_id user-id]))]
    (when (seq where-cond)
      (into [:and] where-cond))))

(defn- paged-runs-join
  "Returns a `:left-join` clause for run listing sort columns that require joining other tables."
  [sort-column]
  (case (keyword sort-column)
    :transform-name [[(t2/table-name :model/Transform) :transform] [:= (u/qualified-key (t2/table-name :model/TransformRun) :transform_id) :transform.id]]
    nil))

(defn- label-case
  "A Honey SQL `:case` expression translating each value of `test-column` per `labels` (a map of raw value to
  display label), falling back to `fallback` (`test-column` itself, by default) when it matches none of them."
  ([test-column
    labels]
   (label-case test-column labels test-column))
  ([test-column
    labels
    fallback]
   (-> [:case]
       (into (mapcat (fn [[value label]] [[:= test-column value] label])) labels)
       (conj :else fallback))))

(defn- first-tag-name-subquery
  "A correlated subquery selecting the translated name of the first tag (by minimum position) assigned to the
  transform for a transform run. `tag-name-labels` translates built-in tag names (e.g. `\"hourly\"`); a tag with no
  matching built-in type displays its own name."
  [tag-name-labels]
  ^:allow-subquery
  {:select [[(label-case :tt.built_in_type tag-name-labels :tt.name) :tag_name]]
   :from   [[(t2/table-name :model/TransformTransformTag) :ttt]]
   :join   [[(t2/table-name :model/TransformTag) :tt] [:= :ttt.tag_id :tt.id]]
   :where  [:and
            [:= :ttt.transform_id (u/qualified-key (t2/table-name :model/TransformRun) :transform_id)]
            [:= :ttt.position ^:allow-subquery
             {:select [[[:min :ttt2.position]]]
              :from   [[(t2/table-name :model/TransformTransformTag) :ttt2]]
              :where  [:= :ttt2.transform_id (u/qualified-key (t2/table-name :model/TransformRun) :transform_id)]}]]})

(defn- paged-runs-order-by
  "Builds a `:order-by` clause for the paged run listing, translating display values for sortable columns per
  `status-labels`/`run-method-labels`/`tag-name-labels` (maps of raw value to display label)."
  [sort-column
   sort-direction
   status-labels
   run-method-labels
   tag-name-labels]
  (let [sort-column               (or (keyword sort-column) :start-time)
        sort-direction            (or (keyword sort-direction) :desc)
        sort-direction-with-nulls (case sort-direction
                                    :asc  :asc-nulls-last
                                    :desc :desc-nulls-first)]
    (conj
     (case sort-column
       :transform-name [[:transform.name sort-direction]]
       :start-time     [[:start_time sort-direction]]
       :end-time       [[:end_time sort-direction-with-nulls]]
       :status         [[(label-case :status status-labels) sort-direction]]
       :run-method     [[(label-case :run_method run-method-labels) sort-direction]]
       :transform-tags [[(first-tag-name-subquery tag-name-labels) sort-direction-with-nulls]]
       ;; In-progress runs (end_time = nil) sink to the bottom in BOTH
       ;; directions — null means "no measurable duration yet," not
       ;; "longest duration."
       :duration       [[[:is :end_time nil] :asc]
                        [(case (mdb/db-type)
                           :postgres [:- :end_time :start_time]
                           :mysql    [:timestampdiff :microsecond :start_time :end_time]
                           :h2       [:datediff [:literal "MILLISECOND"] :start_time :end_time])
                         sort-direction]]
       [[:start_time sort-direction]
        [:end_time   sort-direction-with-nulls]])
     [(u/qualified-key (t2/table-name :model/TransformRun) :id) sort-direction])))

(mr/def ::run-filters
  [:map {:closed true}
   [:started-at-start  [:maybe ms/TemporalInstant]]
   [:started-at-end    [:maybe ms/TemporalInstant]]
   [:ended-at-start    [:maybe ms/TemporalInstant]]
   [:ended-at-end      [:maybe ms/TemporalInstant]]
   [:run-methods       [:maybe [:sequential :string]]]
   [:transform-ids     [:maybe [:or [:set ::lib.schema.id/transform] [:sequential ::lib.schema.id/transform]]]]
   [:transform-tag-ids [:maybe [:or [:set ms/PositiveInt] [:sequential ms/PositiveInt]]]]
   [:statuses          [:maybe [:sequential :string]]]
   [:user-id           [:maybe ::lib.schema.id/user]]])

(mu/defn paged-runs
  "Up to `limit` (offset by `offset`) TransformRuns matching `filters` (see [[paged-runs-where]] for the supported
  keys), sorted by `sort-column`/`sort-direction` (translating `status`, `run-method`, and `transform-tags` sort
  columns per `status-labels`/`run-method-labels`/`tag-name-labels`)."
  [filters            :- ::run-filters
   sort-column        :- [:maybe [:or :keyword :string]]
   sort-direction     :- [:maybe [:or :keyword :string]]
   status-labels      :- [:map-of :string :string]
   run-method-labels  :- [:map-of :string :string]
   tag-name-labels    :- [:map-of :string :string]
   limit              :- ms/PositiveInt
   offset             :- ms/IntGreaterThanOrEqualToZero]
  (let [where-clause (paged-runs-where filters)
        join-clause  (paged-runs-join sort-column)]
    (t2/select :model/TransformRun
               (m/assoc-some {:order-by (paged-runs-order-by sort-column sort-direction status-labels
                                                             run-method-labels tag-name-labels)
                              :offset   offset
                              :limit    limit}
                             :select (when join-clause [(u/qualified-key (t2/table-name :model/TransformRun) :*)])
                             :where where-clause
                             :left-join join-clause))))

(mu/defn paged-run-count
  "The number of TransformRuns matching `filters` (see [[paged-runs-where]] for the supported keys)."
  [filters :- ::run-filters]
  (t2/count :model/TransformRun (m/assoc-some {} :where (paged-runs-where filters))))

(mu/defn latest-runs-reducible
  "Reducible latest TransformRun of each Transform with `transform-ids`."
  [transform-ids :- [:set ::lib.schema.id/transform]]
  (mdb/select-batched-reducible (fn [ids]
                                  (let [ranked ^:allow-subquery {:partition-by :transform_id
                                                                 :order-by     [[:start_time :desc]]}]
                                    (t2/reducible-select :model/TransformRun
                                                         {:with   [[:latest_runs
                                                                    ^:allow-subquery
                                                                    {:select [:* [[:over [[:row_number] ranked]] :rn]]
                                                                     :from   [(t2/table-name :model/TransformRun)]
                                                                     :where  [:in :transform_id ids]}]]
                                                          :select [:*]
                                                          :from   [:latest_runs]
                                                          :where  [:= :rn [:inline 1]]}))) transform-ids))

(mu/defn active-run-for-transform
  "The active TransformRun of the Transform with `transform-id`, or nil. `transform-id` is nil for a
  transform that hasn't been saved yet, in which case there is no run either."
  [transform-id :- [:maybe ::lib.schema.id/transform]]
  (when transform-id
    (t2/select-one :model/TransformRun :transform_id transform-id :is_active true)))

(mu/defn active-run-ids-of-parent
  "The IDs of the active TransformRuns whose `parent-column` is `parent-run-id`."
  [parent-column :- [:enum :job_run_id :dag_run_id]
   parent-run-id :- ms/PositiveInt]
  (vec (t2/select-pks-vec :model/TransformRun parent-column parent-run-id :is_active true)))

(mu/defn lock-active-runs
  "The active TransformRuns among `run-ids`, locked for update."
  [run-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/select :model/TransformRun {:where [:and [:= :is_active true] [:in :id %]]
                                                       :for   :update})
                      run-ids))

(mu/defn last-success-times
  "Rows of Transform ID and the latest `end_time` of its succeeded runs for `transform-ids`."
  [transform-ids :- [:set ::lib.schema.id/transform]]
  (mdb/select-batched #(t2/select :model/TransformRun
                                  {:select   [:transform_id [[:max :end_time] :last_success]]
                                   :where    [:and
                                              [:in :transform_id %]
                                              [:= :status "succeeded"]]
                                   :group-by [:transform_id]})
                      transform-ids))

(mu/defn latest-run-start-times-query
  "HoneySQL map selecting each transform's most recent run `start_time` (any status) as
  `:last_start`, one row per `:transform_id`; optionally restricted to `transform-ids`. The single
  definition of the \"most recent run\" anchor - embedded as the join subquery of the staleness candidates
  ([[metabase.transforms.staleness/stale-transform-candidates]]) and realized by
  [[last-start-times]] for the schedule-freshness check, so the two can't drift apart."
  ([]
   (latest-run-start-times-query nil))
  ([transform-ids :- [:maybe [:or
                              [:set ::lib.schema.id/transform]
                              [:sequential ::lib.schema.id/transform]]]]
   (cond-> ^:allow-subquery {:select   [:transform_id [[:max :start_time] :last_start]]
                             :from     [(t2/table-name :model/TransformRun)]
                             :group-by [:transform_id]}
     (seq transform-ids) (assoc :where [:in :transform_id transform-ids]))))

(mu/defn last-start-times
  "Rows of Transform ID and the latest `start_time` of its runs, any status, restricted to
  `transform-ids` when non-empty - an empty collection means every Transform (see
  [[latest-run-start-times-query]])."
  [transform-ids :- [:maybe [:or
                             [:set ::lib.schema.id/transform]
                             [:sequential ::lib.schema.id/transform]]]]
  (if (seq transform-ids)
    (mdb/select-batched #(t2/select :model/TransformRun (h2x/assert-map-or-nil! (latest-run-start-times-query %)))
                        transform-ids)
    (t2/select :model/TransformRun (h2x/assert-map-or-nil! (latest-run-start-times-query nil)))))

(mu/defn insert-run!
  "Insert `run` and return the new instance."
  [run :- ::transforms.schema/transform-run.update]
  (t2/insert-returning-instance! :model/TransformRun run))

(mu/defn finish-active-run!
  "Apply `changes` to the TransformRun with `run-id` if it is still active, returning the number of rows updated."
  [run-id  :- ms/PositiveInt
   changes :- ::transforms.schema/transform-run.update]
  (t2/update! :model/TransformRun :id run-id :is_active true changes))

(mu/defn update-run!
  "Apply `changes` to the TransformRun with `run-id`, returning the number updated."
  [run-id  :- ms/PositiveInt
   changes :- :map]
  (t2/update! :model/TransformRun :id run-id changes))

(mu/defn set-run-times-of-transform!
  "Set `start_time` and `end_time` of every TransformRun of the Transform with `transform-id`, returning the number
  updated."
  [transform-id :- ::lib.schema.id/transform
   run-time     :- ms/TemporalInstant]
  (t2/update! :model/TransformRun :transform_id transform-id {:start_time run-time :end_time run-time}))

(mu/defn set-table-dependencies!
  "Store each JSON string of `id->dependencies-json` as the cached table dependencies of the Transforms it is the
  value of, returning the number updated, with one statement against their table for each distinct string and
  partition of its ids that publishes no event."
  [id->dependencies-json :- [:map-of ::lib.schema.id/transform :string]]
  (transduce (map (fn [[dependencies-json ids]]
                    (mdb/sum-batched mdb/update-partition-size #(t2/update! (t2/table-name :model/Transform) :id [:in %]
                                                                            {:table_dependencies dependencies-json}) ids)))
             +
             0
             (u/group-by val key id->dependencies-json)))

(mu/defn forget-checkpoints-of-target-databases!
  "Clear the last checkpoint value of every Transform whose target is in one of the Databases with `database-ids`, with
  statements against their table that publish no event. Returns the number updated."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (mdb/sum-batched mdb/update-partition-size
                   #(t2/update! (t2/table-name :model/Transform)
                                {:target_db_id [:in %], :last_checkpoint_value [:not= nil]}
                                {:last_checkpoint_value nil})
                   database-ids))

(mu/defn cancel-active-runs!
  "Mark the active TransformRuns among `run-ids` canceled because the user asked but the run could not be stopped."
  [run-ids :- [:sequential ms/PositiveInt]]
  (mdb/sum-batched mdb/update-partition-size #(t2/update! :model/TransformRun
                                                          :id [:in %]
                                                          :is_active true
                                                          {:status    :canceled
                                                           :end_time  [:now]
                                                           :is_active nil
                                                           :message   "Canceled by user but could not guarantee run stopped."}) run-ids))

(mu/defn mark-runs-canceling!
  "Set the status of the TransformRuns with `run-ids` to canceling."
  [run-ids :- [:sequential {:min 1} ms/PositiveInt]]
  (mdb/sum-batched mdb/update-partition-size #(t2/update! :model/TransformRun :id [:in %] {:status "canceling"}) run-ids))

;;; -------------------------------------------- Run cancelations --------------------------------------------

(mu/defn insert-cancelations-for-active-runs!
  "Record a cancelation request for each of the TransformRuns with `run-ids` that is active and has none yet."
  [run-ids :- [:sequential {:min 1} ms/PositiveInt]]
  (mdb/sum-batched mdb/update-partition-size
                   (fn [ids]
                     (t2/query-one {:insert-into [[(t2/table-name :model/TransformRunCancelation) [:run_id]]
                                                  ^:allow-subquery
                                                  {:select [:r.id]
                                                   :from   [[(t2/table-name :model/TransformRun) :r]]
                                                   :where  [:and
                                                            [:in :r.id ids]
                                                            :r.is_active
                                                            [:not-exists ^:allow-subquery
                                                             {:select [1]
                                                              :from   [[(t2/table-name :model/TransformRunCancelation) :c]]
                                                              :where  [:= :c.run_id :r.id]}]]}]}))
                   run-ids))

(mu/defn cancelations-reducible
  "Reducible TransformRunCancelations."
  []
  (t2/reducible-select :model/TransformRunCancelation))

(mu/defn cancelations-requested-before
  "The run ID and request time of the TransformRunCancelations requested more than `age` `unit`s ago."
  [age  :- ms/PositiveInt
   unit :- :keyword]
  (t2/select [:model/TransformRunCancelation :run_id :time]
             :time [:< [:date-add [:now] (- age) unit]]))

(mu/defn delete-cancelation-for-inactive-run!
  "Delete the TransformRunCancelation of the TransformRun with `run-id` if that run is no longer active."
  [run-id :- ms/PositiveInt]
  (t2/delete! :model/TransformRunCancelation {:where [:and [:= :run_id run-id] (no-active-run-clause)]}))

(mu/defn delete-cancelations-for-inactive-runs!
  "Delete every TransformRunCancelation whose run is no longer active."
  []
  (t2/delete! :model/TransformRunCancelation {:where (no-active-run-clause)}))

;;; ------------------------------------------- Job and DAG runs -------------------------------------------

(mu/defn touch-active-job-run!
  "Stamp `updated_at` on the active TransformJobRun with `run-id`."
  [run-id :- ms/PositiveInt]
  (t2/update! :model/TransformJobRun :id run-id :is_active true {:updated_at [:now]}))

(mu/defn touch-active-dag-run!
  "Stamp `updated_at` on the active TransformDagRun with `run-id`."
  [run-id :- ms/PositiveInt]
  (t2/update! :model/TransformDagRun :id run-id :is_active true {:updated_at [:now]}))

(mu/defn finish-active-job-run!
  "Apply `changes` to the TransformJobRun with `run-id` if it is still active, returning the number of rows
  updated."
  [run-id  :- ms/PositiveInt
   changes :- ::transforms.schema/transform-job-run.update]
  (t2/update! :model/TransformJobRun :id run-id :is_active true changes))

(mu/defn finish-active-dag-run!
  "Apply `changes` to the TransformDagRun with `run-id` if it is still active, returning the number of rows
  updated."
  [run-id  :- ms/PositiveInt
   changes :- ::transforms.schema/transform-dag-run.update]
  (t2/update! :model/TransformDagRun :id run-id :is_active true changes))

(defn- job-run-where
  [job-id
   status
   run-method
   started-at-start
   started-at-end]
  (let [conditions (cond-> []
                     job-id             (conj [:= :job_id job-id])
                     status             (conj [:= :status status])
                     (= status "started") (conj [:= :is_active true])
                     run-method         (conj [:= :run_method run-method])
                     started-at-start   (conj [:>= :start_time started-at-start])
                     started-at-end     (conj [:< :start_time started-at-end]))]
    (when (seq conditions)
      (into [:and] conditions))))

(defn- job-run-order-by
  [sort-column
   sort-direction]
  (let [sort-direction            (or (keyword sort-direction) :desc)
        sort-direction-with-nulls (case sort-direction
                                    :asc  :asc-nulls-last
                                    :desc :desc-nulls-first)]
    (case (keyword sort-column)
      :start_time [[:start_time sort-direction]]
      :end_time   [[:end_time sort-direction-with-nulls]]
      [[:start_time sort-direction]
       [:end_time   sort-direction-with-nulls]])))

(mu/defn job-runs
  "Up to `limit` (offset by `offset`) TransformJobRuns, optionally narrowed to `job-id`, `status`, `run-method`, and
  started in [`started-at-start`, `started-at-end`), sorted by `sort-column`/`sort-direction`."
  [job-id            :- [:maybe ms/PositiveInt]
   status            :- [:maybe :string]
   run-method        :- [:maybe :string]
   started-at-start  :- [:maybe ms/TemporalInstant]
   started-at-end    :- [:maybe ms/TemporalInstant]
   sort-column       :- [:maybe [:or :keyword :string]]
   sort-direction    :- [:maybe [:or :keyword :string]]
   limit             :- ms/PositiveInt
   offset            :- ms/IntGreaterThanOrEqualToZero]
  (t2/select :model/TransformJobRun
             (cond-> {:order-by (job-run-order-by sort-column sort-direction)
                      :offset   offset
                      :limit    limit}
               (job-run-where job-id status run-method started-at-start started-at-end)
               (assoc :where (job-run-where job-id status run-method started-at-start started-at-end)))))

(mu/defn job-run-count
  "The number of TransformJobRuns, optionally narrowed to `job-id`, `status`, `run-method`, and started in
  [`started-at-start`, `started-at-end`)."
  [job-id            :- [:maybe ms/PositiveInt]
   status            :- [:maybe :string]
   run-method        :- [:maybe :string]
   started-at-start  :- [:maybe ms/TemporalInstant]
   started-at-end    :- [:maybe ms/TemporalInstant]]
  (t2/count :model/TransformJobRun
            (if-let [where (job-run-where job-id status run-method started-at-start started-at-end)]
              {:where where}
              {})))

(mu/defn latest-job-runs-reducible
  "Reducible latest TransformJobRun of each TransformJob with `job-ids`."
  [job-ids :- [:set ms/PositiveInt]]
  (mdb/select-batched-reducible (fn [ids]
                                  (let [ranked ^:allow-subquery {:partition-by :job_id
                                                                 :order-by     [[:start_time :desc]]}]
                                    (t2/reducible-select :model/TransformJobRun
                                                         {:with   [[:ranked_runs
                                                                    ^:allow-subquery
                                                                    {:select [:* [[:over [[:row_number] ranked]] :rn]]
                                                                     :from   [(t2/table-name :model/TransformJobRun)]
                                                                     :where  [:in :job_id ids]}]]
                                                          :select [:*]
                                                          :from   [:ranked_runs]
                                                          :where  [:= :rn [:inline 1]]}))) job-ids))

(mu/defn active-job-run-for-job
  "The active TransformJobRun of the TransformJob with `job-id`, or nil."
  [job-id :- ms/PositiveInt]
  (t2/select-one :model/TransformJobRun :job_id job-id :is_active true))

(mu/defn failed-cron-job-runs-between
  "The job ID, start time, and message of the cron TransformJobRuns that failed or timed out in `[start, end)`,
  oldest first."
  [start :- ms/TemporalInstant
   end   :- ms/TemporalInstant]
  (t2/select [:model/TransformJobRun :job_id :start_time :message]
             {:where    [:and
                         [:= :run_method "cron"]
                         [:in :status ["failed" "timeout"]]
                         [:>= :start_time start]
                         [:< :start_time end]]
              :order-by [[:start_time :asc]]}))

(mu/defn insert-job-run!
  "Insert `job-run` and return the new instance."
  [job-run :- ::transforms.schema/transform-job-run.update]
  (t2/insert-returning-instance! :model/TransformJobRun job-run))

(mu/defn active-dag-run-for-transform
  "The active TransformDagRun seeded from the Transform with `transform-id`, or nil."
  [transform-id :- ::lib.schema.id/transform]
  (t2/select-one :model/TransformDagRun :source_transform_id transform-id :is_active true))

(mu/defn insert-dag-run!
  "Insert `dag-run` and return the new instance."
  [dag-run :- ::transforms.schema/transform-dag-run.update]
  (t2/insert-returning-instance! :model/TransformDagRun dag-run))

;;; ------------------------------------------ Root run listing ------------------------------------------

;; Each branch must project the same columns in the same order for the UNION ALL to line up;
;; `[nil :col]` fills in columns a table lacks. The `run_type`/`run_method` discriminators have to be real SQL
;; literals rather than plain strings: a string compiles to a `?` parameter, and H2 cannot work out the type of
;; a parameter in the select list of a derived table (`Unknown data type: "RUN_TYPE"`).

(defn- job-run-subquery
  [transform-ids]
  ^:allow-subquery
  {:select [[[:literal "job"] :run_type]
            :id
            [:job_id :entity_id]
            [:job_name :entity_name]
            [nil :direction]
            [nil :transform_count]
            :run_method
            :status :is_active :start_time :end_time :message
            [nil :user_id]]
   :from   [(t2/table-name :model/TransformJobRun)]
   :where  (if (seq transform-ids)
             ;; only job runs that actually ran one of these transforms
             [:exists ^:allow-subquery {:select [[[:inline 1]]]
                                        :from   [[(t2/table-name :model/TransformRun) :member]]
                                        :where  [:and
                                                 [:= :member.job_run_id (u/qualified-key (t2/table-name :model/TransformJobRun) :id)]
                                                 [:in :member.transform_id transform-ids]]}]
             true)})

(defn- dag-run-subquery
  [transform-ids]
  ^:allow-subquery
  {:select [[[:literal "dag"] :run_type]
            :id
            [:source_transform_id :entity_id]
            [:source_transform_name :entity_name]
            :direction
            :transform_count
            [[:literal "manual"] :run_method]
            :status :is_active :start_time :end_time :message
            :user_id]
   :from   [(t2/table-name :model/TransformDagRun)]
   :where  (if (seq transform-ids)
             [:exists ^:allow-subquery {:select [[[:inline 1]]]
                                        :from   [[(t2/table-name :model/TransformRun) :member]]
                                        :where  [:and
                                                 [:= :member.dag_run_id (u/qualified-key (t2/table-name :model/TransformDagRun) :id)]
                                                 [:in :member.transform_id transform-ids]]}]
             true)})

(defn- transform-run-subquery
  [transform-ids]
  ^:allow-subquery
  {:select [[[:literal "transform"] :run_type]
            :id
            [:transform_id :entity_id]
            [:transform_name :entity_name]
            [nil :direction]
            [nil :transform_count]
            :run_method
            :status :is_active :start_time :end_time :message
            :user_id]
   :from   [(t2/table-name :model/TransformRun)]
   ;; standalone runs only: those not coordinated by a job or DAG run
   :where  (cond-> [:and
                    [:= :job_run_id nil]
                    [:= :dag_run_id nil]]
             (seq transform-ids) (conj [:in :transform_id transform-ids]))})

(defn- union-subquery
  "The UNION ALL of the branches selected by `types` (a subset of `#{:job :dag :transform}`), each optionally
  narrowed to runs touching one of `transform-ids`."
  [types
   transform-ids]
  (let [types (set (or (seq types) #{:job :dag :transform}))]
    ^:allow-subquery
    {:union-all (cond-> []
                  (:job types)       (conj (job-run-subquery transform-ids))
                  (:dag types)       (conj (dag-run-subquery transform-ids))
                  (:transform types) (conj (transform-run-subquery transform-ids)))}))

(defn- root-run-summaries-where
  [statuses
   run-methods
   started-at-start
   started-at-end
   ended-at-start
   ended-at-end]
  (let [where (into [:and] (remove nil?)
                    [(when (seq statuses)    [:in :status (set statuses)])
                     ;; started ⇒ still active, as in the per-table run listings
                     (when (= (set statuses) #{"started"}) [:= :is_active true])
                     (when (seq run-methods) [:in :run_method (set run-methods)])
                     (when started-at-start [:>= :start_time started-at-start])
                     (when started-at-end   [:<  :start_time started-at-end])
                     (when ended-at-start   [:>= :end_time ended-at-start])
                     (when ended-at-end     [:<  :end_time ended-at-end])])]
    (when (> (count where) 1) where)))

(defn- root-run-order-by
  "Standard `:order-by` clause for a paged root-run listing. Sorts by `sort-column` (`:start_time` or `:end_time`;
  anything else — including nil — falls back to ordering by start_time then end_time) in `sort-direction`
  (`:asc`/`:desc`, defaulting to `:desc`), with in-progress rows (null `end_time`) ordered as the most recent: last
  ascending, first descending."
  [sort-column
   sort-direction]
  (let [sort-direction            (or (keyword sort-direction) :desc)
        sort-direction-with-nulls (case sort-direction
                                    :asc  :asc-nulls-last
                                    :desc :desc-nulls-first)]
    (case (keyword sort-column)
      :start_time [[:start_time sort-direction]]
      :end_time   [[:end_time sort-direction-with-nulls]]
      [[:start_time sort-direction]
       [:end_time   sort-direction-with-nulls]])))

(mu/defn root-run-summaries-page :- [:sequential ::transforms.schema/run-summary]
  "Up to `limit` (offset by `offset`) root-run summary rows -- see [[metabase.transforms.run-listing]] -- of `types`
  (a subset of `#{:job :dag :transform}`, or all three when empty), optionally narrowed to `statuses`,
  `run-methods`, started in [`started-at-start`, `started-at-end`), ended in [`ended-at-start`, `ended-at-end`),
  and/or touching one of `transform-ids`, sorted by `sort-column`/`sort-direction`."
  [types             :- [:maybe [:sequential [:enum :job :dag :transform]]]
   statuses          :- [:maybe [:sequential :string]]
   run-methods       :- [:maybe [:sequential :string]]
   started-at-start  :- [:maybe ms/TemporalInstant]
   started-at-end    :- [:maybe ms/TemporalInstant]
   ended-at-start    :- [:maybe ms/TemporalInstant]
   ended-at-end      :- [:maybe ms/TemporalInstant]
   transform-ids     :- [:maybe [:sequential ::lib.schema.id/transform]]
   sort-column       :- [:maybe [:enum :start_time :end_time]]
   sort-direction    :- [:maybe [:enum :asc :desc]]
   limit             :- ms/PositiveInt
   offset            :- ms/IntGreaterThanOrEqualToZero]
  (let [where (root-run-summaries-where statuses run-methods started-at-start started-at-end ended-at-start
                                        ended-at-end)
        base  (cond-> {:from [[(union-subquery types transform-ids) :runs]]}
                where (assoc :where where))]
    (mapv (mr/cached ::run-summary-decoder ::transforms.schema/run-summary
                     (fn [] (mc/decoder ::transforms.schema/run-summary (mtx/json-transformer))))
          (t2/query (merge base {:select   [:*]
                                 :order-by (root-run-order-by sort-column sort-direction)
                                 :limit    limit
                                 :offset   offset})))))

(mu/defn root-run-summaries-count
  "The number of root-run summary rows matching the same filters as [[root-run-summaries-page]]."
  [types             :- [:maybe [:sequential :keyword]]
   statuses          :- [:maybe [:sequential :string]]
   run-methods       :- [:maybe [:sequential :string]]
   started-at-start  :- [:maybe ms/TemporalInstant]
   started-at-end    :- [:maybe ms/TemporalInstant]
   ended-at-start    :- [:maybe ms/TemporalInstant]
   ended-at-end      :- [:maybe ms/TemporalInstant]
   transform-ids     :- [:maybe [:sequential ::lib.schema.id/transform]]]
  (let [where (root-run-summaries-where statuses run-methods started-at-start started-at-end ended-at-start
                                        ended-at-end)
        base  (cond-> {:from [[(union-subquery types transform-ids) :runs]]}
                where (assoc :where where))]
    (:count (first (t2/query (merge base {:select [[[:count :*] :count]]}))))))

(mu/defn app-db-now :- (ms/InstanceOfClass OffsetDateTime)
  "The current time according to the application database."
  []
  (mdb/current-timestamp))

;;; ----------------------------------------------- Other models -----------------------------------------------

(mu/defn database
  "The Database with `database-id`, or nil."
  [database-id :- ::lib.schema.id/database]
  (t2/select-one :model/Database :id database-id))

(mu/defn table
  "The Table with `table-id`, or nil."
  [table-id :- [:maybe ::lib.schema.id/table]]
  (t2/select-one :model/Table :id table-id))

(mu/defn databases
  "The Databases with `database-ids`."
  [database-ids :- [:set ::lib.schema.id/database]]
  (mdb/select-batched #(t2/select :model/Database :id [:in %]) database-ids))

(mu/defn database-exists?
  "Whether a Database with `database-id` exists."
  [database-id :- ::lib.schema.id/database]
  (t2/exists? :model/Database :id database-id))

(mu/defn tables
  "The Tables with `table-ids`."
  [table-ids :- [:set ::lib.schema.id/table]]
  (mdb/select-batched #(t2/select :model/Table :id [:in %]) table-ids))

(mu/defn table-indexes-for-transforms
  "The TableIndexes of the Transforms with `transform-ids`, ordered by index name."
  [transform-ids :- [:set ::lib.schema.id/transform]]
  (mdb/select-batched #(t2/select :model/TableIndex :transform_id [:in %] {:order-by [[:index_name :asc]]})
                      transform-ids))

(mu/defn field
  "The Field with `field-id`, or nil."
  [field-id :- ::lib.schema.id/field]
  (t2/select-one :model/Field :id field-id))

(mu/defn databases-by-ids :- [:sequential :map]
  "The Databases with `database-ids`."
  [database-ids :- [:sequential {:min 1} ::lib.schema.id/database]]
  (mdb/select-batched #(t2/select :model/Database :id [:in %]) database-ids))

(mu/defn active-field-ids-by-names :- [:map-of ::lib.schema.id/table [:map-of :string ::lib.schema.id/field]]
  "A map of Table id to a map of name to ID for the active Fields of the Tables with `table-ids`."
  [table-ids :- [:sequential {:min 1} ::lib.schema.id/table]]
  (reduce (fn [acc {:keys [table_id id], field-name :name}]
            (assoc-in acc [table_id field-name] id))
          {}
          (mdb/select-batched #(t2/select [:model/Field :table_id :name :id] :table_id [:in %] :active true)
                              table-ids)))

(mu/defn active-users
  "The active Users with `user-ids`."
  [user-ids :- [:sequential ::lib.schema.id/user]]
  (mdb/select-batched #(t2/select :model/User :id [:in %] :is_active true) user-ids))

(mu/defn active-admins
  "The active superusers."
  []
  (t2/select :model/User :is_superuser true :is_active true))

(mu/defn user-summaries-by-id
  "A map of ID to the ID, email, and names of the Users with `user-ids`."
  [user-ids :- [:set ::lib.schema.id/user]]
  (mdb/select-batched-map #(t2/select-pk->fn identity [:model/User :id :email :first_name :last_name] :id [:in %])
                          user-ids))

(mu/defn synced-transform-items :- [:sequential ::transforms.schema/transform]
  "The Transforms with `ids`, with their Collection and its ancestors, as remote sync lists them."
  [ids :- [:sequential pos-int?]]
  (let [root (collection.root/hydrated-root-collection :transforms)]
    (-> (mdb/select-batched #(t2/select [:model/Transform :id :name :collection_id] :id [:in %]) ids)
        (t2/hydrate [:collection :effective_ancestors])
        (->> (mapv #(collection.root/hydrate-root-collection % root))))))

(mu/defn synced-transform-tag-items :- [:sequential ::transforms.schema/transform-tag]
  "The TransformTags with `ids`, as remote sync lists them."
  [ids :- [:sequential pos-int?]]
  (mdb/select-batched #(t2/select [:model/TransformTag :id :name] :id [:in %]) ids))

(mu/defn dependency-transform-items :- [:maybe :map]
  "The query of the Transforms the dependencies lists hold for `opts`, as `entity_id`, `name` and `location`: all of
  them for a superuser, those of the source databases a data analyst queries, none for anyone else, located by their
  collection."
  [{:keys [user-id is-superuser? is-data-analyst?]} :- :metabase.dependencies.items/items-opts]
  (when (or is-superuser? is-data-analyst?)
    (let [location (collections.listing/collection-location :collection :transforms)]
      {:select    [[:transform.id :entity_id] [:transform.name :name] [location :location]]
       :from      [[(t2/table-name :model/Transform) :transform]]
       :left-join [[(t2/table-name :model/Collection) :collection] [:= :transform.collection_id :collection.id]]
       :where     (into [:and]
                        (remove nil?)
                        [(when-not is-superuser?
                           (perms/visible-databases-filter-clause
                            :transform.source_database_id
                            {:user-id          user-id
                             :is-superuser?    is-superuser?
                             :is-data-analyst? is-data-analyst?}
                            {:perms/create-queries :query-builder}))])})))

(mu/defn collection-transform-items :- [:maybe :map]
  "The query of the Transforms of the source types the user can use in `collection` that the collection items listing of
  `opts` holds, nil when `opts` restrict the items to those
  created by a user, which Transforms do not record, and none of them when `opts` restrict the items to the pinned
  ones, which no Transform is."
  [collection                              :- :map
   {:keys [pinned-state created-by-id]} :- :map]
  (when (nil? created-by-id)
    (let [enabled-types (transforms.gating/enabled-source-types-for-user)]
      {:select [:id :collection_id :name [[:literal "transform"] :model] :description :entity_id]
       :from   [[(t2/table-name :model/Transform) :transform]]
       :where  [:and
                (collections.listing/poison-when-pinned-clause pinned-state)
                [:= :collection_id (:id collection)]
                (if (seq enabled-types)
                  [:in :source_type enabled-types]
                  [:=
                   [:inline 0]
                   [:inline 1]])]})))

(def ^:private run-model
  "A model of the runs of this module whose rows the run tracking heartbeats and reaps."
  [:enum :model/TransformRun :model/TransformJobRun :model/TransformDagRun])

(mu/defn heartbeat-active-runs!
  "Set `last_heartbeat` to now on the active `model` runs with `run-ids`, returning the number updated."
  [model   :- run-model
   run-ids :- [:sequential ms/PositiveInt]]
  (t2/query (rt/heartbeat-statement model [:is_active true] :last_heartbeat run-ids)))

(mu/defn set-active-runs-terminal!
  "Apply the `terminal` column values to the active `model` runs with `run-ids`, returning the number updated."
  [model    :- run-model
   run-ids  :- [:sequential ms/PositiveInt]
   terminal :- [:map {:closed true}
                [:status    {:optional true} [:maybe [:or :string :keyword]]]
                [:end_time  {:optional true} [:maybe [:or :string [:= [:now]]]]]
                [:ended_at  {:optional true} [:maybe [:or :string [:= [:now]]]]]
                [:is_active {:optional true} [:maybe :boolean]]
                [:message   {:optional true} [:maybe :string]]]]
  [(mdb/sum-batched mdb/update-partition-size #(first (t2/query (rt/terminal-statement model [:is_active true] % terminal))) run-ids)])
