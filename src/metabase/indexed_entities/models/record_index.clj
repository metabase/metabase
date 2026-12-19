(ns metabase.indexed-entities.models.record-index
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojurewerkz.quartzite.triggers :as triggers]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.events.core :as events]
   [metabase.indexed-entities.db :as indexed-entities.db]
   [metabase.indexed-entities.schema :as indexed-entities.schema]
   ;; legacy usage, do not use this in new code
   ^{:clj-kondo/ignore [:discouraged-namespace]} [metabase.legacy-mbql.normalize :as mbql.normalize]
   ;; model-index pk/value refs are stored as legacy field refs; validated against the legacy schema
   ^{:clj-kondo/ignore [:discouraged-namespace]} [metabase.legacy-mbql.schema :as mbql.s]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.query-processor.core :as qp]
   [metabase.search.core :as search]
   [metabase.sync.schedules :as sync.schedules]
   [metabase.task.core :as task]
   [metabase.util.cron :as u.cron]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]
   [toucan2.realize :as t2.realize]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;; model lifecycle ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(methodical/defmethod t2/table-name :model/RecordIndex [_model] :record_index)
(methodical/defmethod t2/table-name :model/RecordIndexValue [_model] :record_index_value)

(derive :model/RecordIndex :metabase/model)
(derive :model/RecordIndex :hook/worktree-id)
(derive :model/RecordIndexValue :metabase/model)
(derive :model/RecordIndexValue :hook/worktree-id)

(derive :model/RecordIndex :hook/created-at-timestamped?)
;; TODO disabled due to issues having an update hook causes, seemingly due to a toucan2 bug
#_(derive :model/RecordIndex :search/indexed)
(derive :model/RecordIndex :search/indexed-deletes)

(t2/define-before-insert :model/RecordIndex
  [model-index]
  (app-db/check-default-worktree (tru "Model indexes can only be created in the default worktree."))
  model-index)

(t2/deftransforms :model/RecordIndex
  ;; TODO (Cam 10/1/25) -- update these to normalize to MBQL 5 Field refs (or stop storing field refs like this in the
  ;; first place!) on the way out
  #_{:clj-kondo/ignore [:deprecated-var]}
  {:pk_ref    mi/transform-legacy-field-ref
   :value_ref mi/transform-legacy-field-ref})

(defn trigger-key
  "Quartz trigger key for the job that refreshes the values of model index `model-index-id`."
  [model-index-id]
  (triggers/key (format "metabase.task.IndexValues.trigger.%d" model-index-id)))

(defn remove-indexing-job
  "Remove the indexing job for `model-index`.

  This and [[trigger-key]] live here rather than with the job itself so that deleting a RecordIndex can cancel its
  trigger without reaching into [[metabase.indexed-entities.task.index-values]], which reads this namespace."
  [model-index]
  (task/delete-trigger! (trigger-key (:id model-index))))

(def max-indexed-values
  "Maximum number of values we will index. Actually take one more than this to test if there are more than the
  threshold."
  25000)

;;;; indexing functions

(defn valid-tuples?
  "Filter function for valid tuples for indexing: an id and a value."
  [[id v]] (and id v))

(mu/defn- fix-expression-refs :- ::mbql.s/FieldOrExpressionRef
  "Convert expression ref into a field ref.

  Expression refs (`[:expression \"full-name\"]`) are how the _query_ refers to a custom column. But nested queries
  don't, (and shouldn't) care that those are expressions. They are just another field. The field type is always
  `:type/Text` enforced by the endpoint to create model indexes."
  [field-ref :- ::mbql.s/FieldOrExpressionRef
   base-type :- ::lib.schema.common/base-type]
  (case (first field-ref)
    :field field-ref
    :expression (let [[_ expression-name] field-ref]
                  ;; api validated that this is a text field when the model-index was created. When selecting the
                  ;; expression we treat it as a field.
                  [:field expression-name {:base-type base-type}])
    (throw (ex-info (format "Invalid field ref for indexing: %s" field-ref)
                    {:field-ref field-ref
                     :valid-clauses [:field :expression]}))))

(mu/defn- values-query
  "The query selecting `[pk value]` tuples from `model-index`'s model: every record when `pk` is nil, otherwise just
  the record with that primary key."
  [model-index :- ::indexed-entities.schema/model-index
   pk          :- [:maybe :int]]
  (let [model     (indexed-entities.db/card (:model_id model-index))
        fix       (mu/fn [field-ref :- ::mbql.s/FieldOrExpressionRef
                          base-type :- ::lib.schema.common/base-type]
                    ;; stored value/pk refs are legacy MBQL; normalize as legacy before use
                    (-> field-ref #_{:clj-kondo/ignore [:deprecated-var]} mbql.normalize/normalize-field-ref (fix-expression-refs base-type)))
        ;; :type/Text and :type/Integer are ensured at creation time on the api.
        value-ref (-> model-index :value_ref (fix :type/Text))
        pk-ref    (-> model-index :pk_ref (fix :type/Integer))]
    ;; TODO (Cam 10/1/25) -- update this to generate the query using Lib
    {:database (:database_id model)
     :type     :query
     :query    (cond-> {:source-table (format "card__%d" (:id model))
                        :breakout     [pk-ref value-ref]
                        :limit        (inc max-indexed-values)}
                 pk (assoc :filter [:= pk-ref pk]
                           :limit  1))}))

(defn- field-type
  "The effective type of `field`, or its base type."
  [field]
  ((some-fn :effective_type :base_type) field))

(defn indexable-field-error
  "Why search cannot index the rows of `table` by `field`, given the primary key Fields `pk-fields` of the table, or
  nil when it can: the field must be an active top-level text Field of a Table that is not hidden, with exactly one
  primary key, an integer."
  [field table pk-fields]
  (cond
    (or (nil? field) (not (:active field)))
    (tru "The field does not exist.")

    (or (nil? table) (not (:active table)) (= :hidden (:data_layer table)))
    (tru "The table of the field is not available.")

    (not (isa? (field-type field) :type/Text))
    (tru "Only text fields can be searched by.")

    (or (:parent_id field) (seq (:nfc_path field)))
    (tru "Nested fields cannot be searched by.")

    (not= 1 (count pk-fields))
    (tru "The table must have exactly one primary key.")

    (not (isa? (field-type (first pk-fields)) :type/Integer))
    (tru "The primary key of the table must be an integer.")))

(mu/defn field-index-source :- [:map
                                [:error    {:optional true} :string]
                                [:field    {:optional true} :map]
                                [:table    {:optional true} :map]
                                [:pk-field {:optional true} :map]]
  "The Field with `field-id`, its Table and the Table's primary key Field, or `:error` when search cannot index the rows
  of the Table by the Field."
  [field-id :- ::lib.schema.id/field]
  (let [field     (indexed-entities.db/field field-id)
        table     (some-> field :table_id indexed-entities.db/table)
        pk-fields (if table (indexed-entities.db/primary-key-fields (:id table)) [])]
    (if-let [error (indexable-field-error field table pk-fields)]
      {:error error}
      {:field field :table table :pk-field (first pk-fields)})))

(mu/defn indexable-field-ids :- [:set ::lib.schema.id/field]
  "The ids of the Fields among `field-ids` by which search can index the rows of their Table, read in a fixed number of
  statements."
  [field-ids :- [:sequential ::lib.schema.id/field]]
  (let [fields       (indexed-entities.db/fields-by-ids field-ids)
        table-ids    (into [] (comp (keep :table_id) (distinct)) fields)
        id->table    (into {} (map (juxt :id identity)) (indexed-entities.db/tables-by-ids table-ids))
        id->pk-fields (group-by :table_id (indexed-entities.db/primary-key-fields-of-tables table-ids))]
    (into #{}
          (comp (remove #(indexable-field-error % (id->table (:table_id %)) (id->pk-fields (:table_id %) [])))
                (map :id))
          fields)))

(mu/defn check-search-indexable-field :- :nil
  "Throw a 400 unless search can index the rows of the Table of the Field with `field-id` by the Field."
  [field-id :- ::lib.schema.id/field]
  (when-let [error (:error (field-index-source field-id))]
    (throw (ex-info error {:status-code 400}))))

(defn- field-values-query
  "The query selecting the `[pk value]` rows of `table` by its primary key Field `pk-field` and `field`."
  [{:keys [field table pk-field]}]
  (let [mp (lib-be/application-database-metadata-provider (:db_id table))]
    (-> (lib/query mp (lib.metadata/table mp (:id table)))
        (lib/with-fields [(lib.metadata/field mp (:id pk-field)) (lib.metadata/field mp (:id field))])
        (lib/limit (inc max-indexed-values)))))

(defn- source-query
  "The query selecting the `[pk value]` rows to index for `model-index`, or `:error` when there is none."
  [model-index]
  (if-let [field-id (:field_id model-index)]
    (let [{:keys [error] :as source} (field-index-source field-id)]
      (if error
        {:error error}
        {:query (field-values-query source)}))
    {:query (values-query model-index nil)}))

(mu/defn ^:private fetch-values
  [model-index :- ::indexed-entities.schema/model-index]
  (try
    (let [{:keys [error query]} (source-query model-index)]
      (if error
        [error []]
        [nil (filter valid-tuples? (:rows (:data (qp/process-query query))))]))
    (catch Exception e
      (log/warnf "Error fetching indexed values for record index %s: %s" (:id model-index) (ex-message e))
      [(ex-message e) []])))

(mu/defn value-for-pk :- [:maybe :string]
  "The indexed value of the record of `model-index`'s model whose primary key is `pk`, as the current user sees it:
  the model is queried through the QP, so data permissions, sandboxing, impersonation and routing all apply. This
  deliberately never reads `record_index_value`, which is a lens-free copy shared by every user and reachable only
  through search. Nil when no record matches or the user may not run the model."
  [model-index :- ::indexed-entities.schema/model-index
   pk          :- :int]
  (try
    (let [[[_pk value]] (->> (qp/process-query (values-query model-index pk))
                             :data :rows (filter valid-tuples?))]
      (some-> value str))
    (catch Exception e
      (log/debugf "Could not read indexed value %s of model %s: %s" pk (:model_id model-index) (ex-message e))
      nil)))

(defn find-changes
  "Find additions and deletions in indexed values. `source-values` are from the db, `indexed-values` are what we
  currently have indexed.

  We have to identity values no longer in the set, values that must be added to the index, and primary keys which now
  have a different value. Updates will come out as a deletion and an addition. In the future we could make these an
  update if desired."
  [{:keys [current-index source-values]}]
  (let [current (set current-index)
        ;; into {} to ensure that each id appears only once. Later values "win".
        source  (set (into {} source-values))]
    {:additions (set/difference source current)
     :deletions (set/difference current source)}))

;;; ------------------------------------------------------ Writes ------------------------------------------------------

(mu/defn add-values!
  "Add indexed values to the record_index_value table."
  [model-index :- ::indexed-entities.schema/model-index]
  (let [[error-message values-to-index] (fetch-values model-index)
        current-index-values            (into #{}
                                              (map (juxt :model_pk :name))
                                              (indexed-entities.db/model-index-values (:id model-index)))]
    (if-not (str/blank? error-message)
      (indexed-entities.db/mark-model-index-error! (:id model-index) error-message)
      (try
        (t2/with-transaction [_conn]
          (let [{:keys [additions deletions]} (find-changes {:current-index current-index-values
                                                             :source-values values-to-index})]
            (when (seq deletions)
              (doseq [deletions-part (partition-all 10000 deletions)
                      :let [search-model-ids (map (fn [[pk]]
                                                    (str (:id model-index) ":" pk))
                                                  deletions-part)]]
                (indexed-entities.db/delete-model-index-values! (:id model-index) (->> deletions-part (map first)))
                (search/delete! :model/RecordIndexValue search-model-ids)))
            (when (seq additions)
              (doseq [additions-part (partition-all 10000 additions)]
                (indexed-entities.db/insert-model-index-values!
                 (map (fn [[id v]]
                        {:name           v
                         :model_pk       id
                         :model_index_id (:id model-index)})
                      additions-part)))))
          (indexed-entities.db/mark-model-index-indexed! (:id model-index)
                                                         (if (> (count values-to-index) max-indexed-values)
                                                           "overflow"
                                                           "indexed")))
        (transduce (comp (map t2.realize/realize)
                         (partition-all app-db/create-partition-size)
                         (map search/bulk-update!))
                   (constantly nil)
                   nil
                   (indexed-entities.db/model-index-values-reducible (:id model-index)))
        (catch Exception e
          (log/errorf "Error saving the values of record index %d: %s" (:id model-index) (ex-message e))
          (indexed-entities.db/mark-model-index-error! (:id model-index) (ex-message e)))))))

(defn default-schedule
  "Default sync schedule for indexed values. Defaults to randomly once a day."
  []
  (u.cron/schedule-map->cron-string (sync.schedules/randomly-once-a-day)))

(defn- prepare-model-indexes
  "The RecordIndex rows that the `rows` of a call give: each with the default schedule and the initial state."
  [rows]
  (mapv (fn [{:keys [model-id pk-ref value-ref creator-id]}]
          {:model_id   model-id
           :pk_ref     pk-ref
           :value_ref  value-ref
           :schedule   (default-schedule)
           :state      "initial"
           :creator_id creator-id})
        rows))

(defn- prepare-field-indexes
  "The RecordIndex rows of Fields that the `rows` of a call give: each with the default schedule and the initial state."
  [rows]
  (mapv #(assoc % :schedule (default-schedule) :state "initial") rows))

(mu/defn create-field-indexes! :- [:sequential :map]
  "Create the RecordIndex of the Field of each of `rows`, with the default schedule and the initial state, and return
  the new instances in order, in one transaction, publishing their create event."
  [rows :- [:sequential ::indexed-entities.schema/field-index.create]]
  (app-db/create-batched! :model/RecordIndex rows
                          {:before-create prepare-field-indexes
                           :after-create  #(events/publish-event! :event/model-index-create (events/create-event %))}))

(mu/defn create-model-indexes! :- [:sequential :map]
  "Create a RecordIndex from each of `rows`, with the default schedule and the initial state, and return the new
  instances in order, in one transaction, publishing their create event."
  [rows :- [:sequential ::indexed-entities.schema/model-index.create]]
  (app-db/create-batched! :model/RecordIndex rows
                          {:before-create prepare-model-indexes
                           :after-create  #(events/publish-event! :event/model-index-create (events/create-event %))}))

(defn- remove-indexing-jobs-and-publish!
  "Remove the indexing jobs of the RecordIndexes `rows`, then publish their delete event."
  [rows]
  (run! remove-indexing-job rows)
  (events/publish-event! :event/model-index-delete (events/delete-event rows)))

(mu/defn delete-model-indexes! :- :nil
  "Delete the RecordIndexes with `ids` in one transaction, removing their indexing jobs and publishing their delete event
  right before the first statement."
  [ids :- [:sequential ms/PositiveInt]]
  (app-db/delete-batched! :model/RecordIndex ids {:before-delete remove-indexing-jobs-and-publish!}))

;;; ------------------------------------------------------ Specs -------------------------------------------------------

(defmethod app-db-copy/spec :model/RecordIndex [_model]
  {:skip? false})

(defmethod app-db-copy/spec :model/RecordIndexValue [_model]
  {:skip?    false
   :sequence false})

(defmethod search/spec :model/RecordIndexValue
  [_model]
  {"indexed-entity"
   {:visibility   :app-user
    :attrs        {:id            [:concat_ws ":" :model_index_id :model_pk]
                   :collection-id :collection.id
                   :creator-id    false
                   ;; this seems wrong, I'd expect it to track whether the model is archived.
                   :archived      false
                   :database-id   :model.database_id
                   :created-at    false
                   :updated-at    false}
    :search-terms [:name]
    :render-terms {:collection-name :collection.name
                   :collection-type :collection.type
                   :model-id        :model.id
                   :model-name      :model.name
                   :pk-ref          :model_index.pk_ref
                   :model-index-id  :model_index.id}
    :where        [:not= :model_index.model_id nil]
    :joins        {:model_index [:model/RecordIndex [:= :model_index.id :this.model_index_id]]
                   :model       [:model/Card [:= :model.id :model_index.model_id]]
                   :collection  [:model/Collection [:= :collection.id :model.collection_id]]}}

   "indexed-record"
   {:visibility   :app-user
    :attrs        {:id            [:concat_ws ":" :model_index_id :model_pk]
                   :collection-id false
                   :creator-id    false
                   :archived      false
                   :database-id   :table.db_id
                   :created-at    false
                   :updated-at    false}
    :search-terms [:name]
    :render-terms {:table-id       :table.id
                   :table-name     [:coalesce :table.display_name :table.name]
                   :database-name  :database.name
                   :model-index-id :record_index.id}
    :where        [:not= :record_index.field_id nil]
    :joins        {:record_index [:model/RecordIndex [:= :record_index.id :this.model_index_id]]
                   :field        [:model/Field [:= :field.id :record_index.field_id]]
                   :table        [:model/Table [:= :table.id :field.table_id]]
                   :database     [:model/Database [:= :database.id :table.db_id]]}}})
