(ns metabase-enterprise.action-v2.models.undo
  (:require
   [metabase-enterprise.action-v2.db :as action-v2.db]
   [metabase.actions.core :as actions]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.models.interface :as mi]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.util.match :as match]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(def ^:private retention-total-batches 100)
(def ^:private retention-total-rows 1000)
(def ^:private retention-batches-per-scope 100)
(def ^:private retention-batches-per-user 50)

(methodical/defmethod t2/table-name :model/Undo [_model] :data_edit_undo_chain)

(t2/deftransforms :model/Undo
  {:row_pk     mi/transform-json
   :raw_before mi/transform-json
   :raw_after  mi/transform-json})

(doto :model/Undo
  (derive :metabase/model)
  (derive :hook/timestamped?))

(defn- nested-sort
  "Sort every map within the data structure."
  [x]
  (match/replace-all x #'map? (into (sorted-map) &match)))

(defn- serialize-scope
  "Convert the scope map or string into a stable string we can do example matches on in the database. Idempotent."
  [scope]
  (if (string? scope)
    scope
    ;; For now :type is ignored for undo scope, but once the FE starts passing it in, we'll probably change that.
    (or (some-> scope actions/normalize-scope (dissoc :type) nested-sort pr-str) "unknown")))

(defn- next-batch [undo? user-id scope]
  ;; For now, we assume all the changes are to the same table.
  ;; In the future, we might want to skip multi-table changes when using cmd-Z.
  ;; We may also want to filter based on the type of interaction that caused the change (e.g., grid, workflow, etc)
  (action-v2.db/next-undo-batch undo? user-id (serialize-scope scope)))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(defn- batch-to-prune-from
  "Return the largest batch_num that we should no longer retain, if we only want to keep a certain number of batches
  in the optional `scope` or belonging to the optional `user-id`. Returns 0 if we do not need to prune anything."
  [batches-to-keep & {:keys [scope user-id]}]
  (-> (action-v2.db/batch-to-prune-from batches-to-keep scope user-id)
      first
      :batch_num
      (or 0)))

(defn- batch-to-prune-from-for-rows
  "This is like [[batch-to-prune-from], except that we're enforcing a max on the row count."
  [rows-to-keep]
  (-> (action-v2.db/batch-to-prune-from-for-rows rows-to-keep)
      first
      :batch_num
      (or 0)))

(defn- prune-from-batch! [batch-num & {:keys [scope user-id]}]
  (action-v2.db/delete-undo-batches-up-to! batch-num scope user-id))

(defn- prune-batches! [batches-to-keep & {:keys [scope user-id] :as narrowing}]
  (prune-from-batch! (batch-to-prune-from batches-to-keep :scope scope :user-id user-id) narrowing))

(defn- next-sequence!
  [seq-name]
  (if-let [batch-num (action-v2.db/lock-sequence-next-val seq-name)]
    (do
      (action-v2.db/set-sequence-next-val! seq-name (inc batch-num))
      batch-num)
    (do
      (action-v2.db/insert-sequence! seq-name 2)
      1)))

;; This will be used to fix conflict false positives
#_(defn- diff-keys
    "Give the sorted list of keys on which m1 and m2 differ."
    [m1 m2]
    (->> (into (apply sorted-set (keys m1)) (keys m2))
         (filter #(not= (get m1 %) (get m2 %)))))

(defn- conflict?
  "Has another change superseded this batch, making it non-undoable? Typically, will mean someone else has edited it."
  [undo? batch]
  (let [row-pks   (into #{} (map :row_pk) batch)
        table-ids (into #{} (map :table_id) batch)
        {:keys [batch_num]} (first batch)]
    ;; TODO fix false positives in multi-table case where row-pks are ambiguous
    ;; PRODUCT: We probably also want to fix false positive conflicts when different columns were changed
    ;; Idea: Select all potential conflicting undos, check for any whose changed keys overlap with ours.
    ;; Can store a precalculated [[diff-keys]] on each :model/Undo row, or even normalize into its own table and do
    ;; conflict detection completely in SQL.
    ;; This normal form may make maintenance of the history a bit too expensive however.
    (action-v2.db/superseding-change-exists? undo? table-ids row-pks batch_num)))

(defn- categorize [{:keys [raw_before raw_after]}]
  (cond
    (nil? raw_before) :create
    (nil? raw_after)  :delete
    :else             :update))

(def ^:private invert
  {:create :delete
   :update :update
   :delete :create})

(def ^:private category->op
  {:create :created
   :update :updated
   :delete :deleted})

(defn- batch->rows
  "Given the undo snapshots for some batch update, return the corresponding row updates."
  [undo? batch]
  (let [k (if undo? :raw_before :raw_after)]
    (for [b batch]
      (merge (:row_pk b) (k b)))))

(defn- update-table-data!
  "Revert the underlying table data."
  [undo-or-redo context batch]
  (let [undo? (= :undo undo-or-redo)]
    ;; Do a single perform-nested-action! call
    (doseq [[[table-id category] sub-batch] (u/group-by (juxt :table_id categorize) batch)
            :let [rows   (batch->rows undo? sub-batch)
                  inputs (map #(array-map :table-id table-id :row (update-keys % u/qualified-name)) rows)]]
      (case (if undo? (invert category) category)
        :create (try (actions/perform-nested-action! :table.row/create context inputs)
                     (catch Exception e
                       ;; Sometimes cols don't support a custom value being provided, e.g., GENERATED ALWAYS AS IDENTITY
                       (throw (ex-info "Failed to un-delete row(s)"
                                       {:error     :undo/cannot-undelete
                                        :batch-num (:batch_num (first batch))
                                        :table-id  table-id
                                        :pks       (map :row_pk batch)}
                                       e))))
        :update (actions/perform-nested-action! :table.row/update context inputs)
        :delete (actions/perform-nested-action! :table.row/delete context inputs)))
    ;; don't leak action outputs, we don't want to accidentally create more coupling to them.
    true))

(defn- undo*! [undo-or-redo context user-id scope]
  (let [undo? (= :undo undo-or-redo)
        batch (next-batch undo? user-id scope)]
    (cond
      (not (seq batch)) (throw (ex-info (if undo?
                                          "No previous versions found"
                                          "No subsequent versions found")
                                        {:error   :undo/none
                                         :user-id user-id
                                         :scope   scope}))
      (some (comp false? :undoable) batch)
      (throw (ex-info "Batch contains changes that are not undoable"
                      {:error     :undo/cannot-undo
                       :user-id   user-id
                       :scope     scope
                       :batch-num (:batch_num (first batch))}))
      (conflict? undo? batch) (throw (ex-info "Blocked by other changes"
                                              ;; It would be nice if we gave the batch_num for the first conflict.
                                              {:error   :undo/conflict
                                               :user-id user-id
                                               :scope   scope}))
      :else
      (do (update-table-data! undo-or-redo context batch)
          (action-v2.db/mark-batch-undone! (:batch_num (first batch)) undo?)
          (for [[table-id sub-batch] (u/group-by :table_id batch)
                :let [rows (batch->rows undo? sub-batch)]
                [delta row] (map vector sub-batch rows)
                :let [category ((if undo? invert identity) (categorize delta))]]
            {:op       (category->op category)
             :table-id table-id
             :row      row})))))

(mu/defn track-change!
  "Insert the snapshots of the edits the user with `user-id` made in `scope`, then prune the history."
  [user-id                  :- ms/PositiveInt
   scope                    :- [:or :string :map]
   table-id->row-pk->values :- [:map-of ms/PositiveInt [:map-of :map :map]]]
  (let [scope (serialize-scope scope)]
    (t2/with-transaction [_conn]
      (let [next-batch-num (next-sequence! "undo_batch_num")]
        (action-v2.db/insert-undos!
         (for [[table-id table-updates] table-id->row-pk->values
               [row-pk values] table-updates]
           (merge {:batch_num  next-batch-num
                   :table_id   table-id
                   :user_id    user-id
                   :row_pk     row-pk
                   :scope      scope
                   ;; default value, can be override in values
                   :undoable   true}
                  values)))))
    ;; Delete snapshots that have been undone, as we keep a linear history and will no longer be able to "redo" them.
    (when-let [{:keys [batch_num]} (first (next-batch false user-id scope))]
      (action-v2.db/delete-undone-batches-from! batch_num scope))
    ;; Pruning. Fairly naive implementation. Doesn't assume we were fully pruned before this update.
    (prune-from-batch! (max (batch-to-prune-from-for-rows retention-total-rows)
                            (batch-to-prune-from retention-total-batches)))
    (prune-batches! retention-batches-per-scope :scope scope)
    (prune-batches! retention-batches-per-user :user-id user-id)))

(mu/defn undo!
  "Roll back the last change the user with `user-id` made in `scope`."
  [context :- :map
   user-id :- [:maybe ms/PositiveInt]
   scope   :- [:maybe [:or :string :map]]]
  (undo*! :undo context user-id scope))

(mu/defn redo!
  "Reapply the last change the user with `user-id` rolled back in `scope`."
  [context :- :map
   user-id :- [:maybe ms/PositiveInt]
   scope   :- [:maybe [:or :string :map]]]
  (undo*! :redo context user-id scope))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/Undo [_model]
  {:skip? true})

(defmethod serialization.spec/spec :model/Undo [_model]
  nil)
