(ns metabase.search.events
  "The search index as a consumer of the lifecycle events of the models that feed it: the writes of a batch enqueue
  one ingestion each for the rows created, the rows updated and the rows deleted, and one for what is under the
  Collections that the batch moved. The documents that a delete leaves unpurgeable are enumerated at the delete,
  before it runs, and checked once it commits."
  (:require
   [clojure.string :as str]
   [metabase.app-db.core :as app-db]
   [metabase.config.core :as config]
   [metabase.events.core :as events]
   [metabase.premium-features.core :as premium-features]
   [metabase.search.core :as search]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.spec :as search.spec]
   [metabase.search.worktree :as search.worktree]
   [metabase.util.events :as u.events]
   [metabase.util.log :as log]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- feeds-index?
  "Whether the `operation` of a write of `model`, which has a search spec or derives `:search/indexed` as the models
  that only feed the document of another model do, can change the search index."
  [model operation]
  (or (search/indexed-model? model)
      (isa? model :search/indexed)
      (and (= :delete operation) (isa? model :search/indexed-deletes))))

(defn- revision-readers
  "The search models whose documents read the latest Revision of their entity, by the `:model` that a Revision names
  the entity with, such as `{\"Card\" #{\"card\" \"dataset\" \"metric\"}}`."
  []
  (reduce-kv (fn [readers search-model {:keys [model joins]}]
               (cond-> readers
                 (some (comp #{:model/Revision} first) (vals joins))
                 (update (name model) (fnil conj #{}) search-model)))
             {}
             (search.spec/specifications)))

(defn- revised-model
  "The `:model` that names the entity whose documents the `event` of the creation of a Revision refreshes, or nil for
  any other event."
  [{:keys [model operation object]}]
  (when (and (= :model/Revision model)
             (= :create operation)
             (contains? (revision-readers) (:model object)))
    (:model object)))

(defn- reindex-revised!
  "Reindex, by its own id, each entity that the Revision create `events` name, but only the documents that read its
  Revision."
  [events]
  (let [readers (revision-readers)]
    (doseq [[revised-model ids] (update-vals (group-by revised-model events)
                                             #(into [] (comp (map (comp :model_id :object)) (distinct)) %))]
      ;; The other documents that join the entity, such as a model's indexed values and actions, read none of the
      ;; Revision, so a model's every save would re-derive them all for nothing.
      (doseq [batch (partition-all app-db/delete-partition-size ids)]
        (search/reindex-documents! (map #(t2/instance (keyword "model" revised-model) {:id %}) batch)
                                   (readers revised-model))))))

(defn- capture-dependents
  "The documents that the delete of the rows of the delete `events` of one model leaves unpurgeable, skipping the
  enumeration on a search error, which must not fail the delete, and leaving those documents to the scheduled reindex."
  [events]
  (when-let [{:keys [model operation]} (first events)]
    (when (and (= :delete operation)
               (feeds-index? model operation)
               (not search.ingestion/*disable-updates*)
               (search/supports-index?))
      (try
        (reduce search/add-cascading-documents
                nil
                (partition-all app-db/delete-partition-size
                               (map #(t2/instance model (:previous-object %)) events)))
        (catch InterruptedException e
          (.interrupt (Thread/currentThread))
          (log/errorf e "Interrupted; skipping search cascade enumeration for %s" model)
          nil)
        (catch Exception e
          (log/errorf e "Skipping search cascade enumeration for %s" model)
          nil)))))

(defn- updated-instance
  "The row of an update as an instance whose changes are the columns that the update set."
  [{:keys [model object previous-object changed]}]
  ;; The columns come from `changed`, not from a diff of `object` against `previous-object`, because the timestamp
  ;; hook sets `updated_at` as SQL, so `object` carries the old value and a diff misses it. The instance starts without
  ;; those columns so that each counts as changed, whether or not its value in `object` differs.
  (merge (t2/instance model (apply dissoc (into {} previous-object) changed))
         (select-keys object changed)))

(defn- handle-deleted!
  "Hand off the re-derivation of the documents of the `deleted` rows once the transaction commits."
  [deleted]
  (let [instances  (mapv #(t2/instance (:model %) (:previous-object %)) deleted)
        dependents (apply merge-with into (keep capture-dependents (vals (group-by :model deleted))))
        steps      (cond-> []
                     (search/feeds-documents? instances)
                     (conj (fn [] (run! search/bulk-update! (partition-all app-db/delete-partition-size instances))))

                     (seq dependents)
                     (conj (fn [] (search/reconcile-cascading-documents! dependents))))]
    (when (seq steps)
      (apply search/after-commit! "delete" steps))))

(defn- worktree-table-instance
  "The Table of the TableUserSettings update `event` as an updated instance, changed in the columns of the Table that
  the update set, in a remote sync worktree other than the default one; nil otherwise.
  There the write leaves the Table's row as it is, and the worktree's view of the Table reads those columns from the
  settings row, so no event of the Table announces the change. A `<column>_set` flag counts as a change to `<column>`."
  [{:keys [model object changed]}]
  (when (and (= :model/TableUserSettings model) (app-db/non-default-worktree?))
    (let [columns (into #{} (map #(keyword (str/replace (name %) #"_set$" ""))) changed)]
      (merge (t2/instance :model/Table {:id (:table_id object)})
             (into {} (map (fn [column] [column (get object column)])) columns)))))

(defn- moved-collection?
  "Whether `instance`, an updated row, is a Collection whose `location` changed."
  [instance]
  (and (= :model/Collection (t2/model instance))
       (contains? (t2/changes instance) :location)))

(defn- wanted?
  "Whether the row `event` changes a search document."
  [{:keys [model operation] :as event}]
  (or (feeds-index? model operation) (revised-model event)))

(defn- handle-events!
  "Enqueue the search work of the lifecycle `events` in the remote sync worktree this thread works in."
  [events]
  (let [revised (filter revised-model events)
        events  (filter #(feeds-index? (:model %) (:operation %)) events)
        by-op   (group-by :operation events)
        created (map #(t2/instance (:model %) (:object %)) (:create by-op))
        updated (concat (map updated-instance (:update by-op))
                        (keep worktree-table-instance (:update by-op)))
        deleted (:delete by-op)]
    ;; A Revision is no row of a document: the entity it records is reindexed by its own id, whichever Revisions
    ;; the batch inserted after it.
    (when (seq revised)
      (reindex-revised! revised))
    (run! search/bulk-update! (partition-all app-db/create-partition-size created))
    (run! search/update-changed! (partition-all app-db/update-partition-size updated))
    (search/reindex-collection-subtrees! (filter moved-collection? updated))
    (when (seq deleted)
      (handle-deleted! deleted))))

(defn- shared-row?
  "Whether the write `event` can change the documents of remote sync worktrees other than the one it was made in.
  Those are the writes to Databases and Tables, and the creates and deletes of the default worktree's
  TableUserSettings rows."
  [{:keys [model operation]}]
  (boolean (or (search.ingestion/shared-model? model)
               ;; Whether the default worktree has a settings row decides which Tables each worktree's index holds, see
               ;; [[metabase.search.db/own-table-ids]]. No other worktree reads the row's values, so updates don't count.
               (and (= :model/TableUserSettings model)
                    (#{:create :delete} operation)
                    (not (app-db/non-default-worktree?))))))

(defn- handle!
  [events _all]
  (when-not search.ingestion/*disable-updates*
    ;; A write to a row every remote sync worktree reads changes it for all of them, wherever it was made, so it is
    ;; indexed in the default worktree and in each other worktree with an index, whose own documents can read the row.
    (let [{shared true own false} (group-by shared-row? events)]
      (when (seq shared)
        (app-db/with-default-worktree-scope
          (handle-events! shared))
        ;; Both checks read no table, so an instance without the feature pays nothing for them. The feature is the
        ;; check, not `remote-sync/worktrees-enabled?`, since a read-only instance keeps the indexes it has.
        (when (and (search/supports-index?) (premium-features/has-feature? :remote-sync))
          (search.ingestion/in-indexed-worktrees! "the changes to shared rows" #(handle-events! shared))))
      (handle-events! own))))

(events/derive! :metabase/lifecycle-event ::search)

(events/derive! ::worktree-create :metabase/event)
(events/derive! :event/remote-sync-worktree-create ::worktree-create)

(methodical/defmethod events/publish-event! ::worktree-create
  [_topic {:keys [worktree-id]}]
  ;; Built now, while the worktree is empty, the index then takes the worktree's writes, including those of its pulls.
  ;; The build runs on a connection of its own, which cannot see the worktree before the commit. On MySQL it would wait
  ;; for the creating transaction while it holds the index's lock, which that transaction may need.
  ;; In tests the build would outlive the test's worktree, and hold the lock that other tests' builds take.
  (when-not config/is-test?
    (app-db/do-after-commit
     #(app-db/with-worktree-scope worktree-id
        (search.worktree/request-index-build!)))))

(methodical/defmethod events/publish-event! ::search
  [topic event]
  (when-let [events (not-empty (filterv wanted? (u.events/row-events topic event)))]
    (handle! events events)))
