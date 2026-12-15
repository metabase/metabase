(ns metabase.warehouse-schema.workspace-copy-test-util
  "Helpers for tests that link a Table to its copy in a workspace, or that choose how a scope reads whether its worktree
  has copies."
  (:require
   [metabase.app-db.worktree :as mdb.worktree]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- worktree-has-remappings?
  "Whether the worktree with `worktree-id` has a remapping, read from the table, as the enterprise reader reads it in
  the default worktree in workspace mode, and in every other worktree."
  [worktree-id]
  (mdb.worktree/with-all-worktrees-scope
    (t2/exists? :table_remapping :worktree_id worktree-id)))

(defn do-with-copies-read!
  "Call `thunk` with `read`, a function of a worktree id, as the way that a scope reads whether that worktree has
  copies ([[mdb.worktree/read-copies?]])."
  [read thunk]
  (with-redefs [mdb.worktree/read-copies? read]
    (thunk)))

(defmacro with-copies-read
  "Run `body` with every worktree, the default one included, having copies while it has a remapping, read from the app
  DB once for each scope: as on an instance in workspace mode, also without the enterprise code."
  [& body]
  `(do-with-copies-read! #'worktree-has-remappings? (fn [] ~@body)))

(defmacro with-copies-known
  "Run `body` with every worktree having copies, with `copies?` true, or none, with no read of the app DB."
  [copies? & body]
  `(do-with-copies-read! (constantly ~copies?) (fn [] ~@body)))

(defn- link-rows!
  "Mark the Table and Field rows of the Table with `copy-id` as the copy, in the worktree of this thread, of the Table
  with `target-id`, as the link of a remapping does: each top-level Field of the copy names the top-level Field of the
  target with its name, or else with its name in another case. Like the sync of the copy in a run, first give the copy
  an inactive Field for each top-level Field of the target that no Field of the copy matches."
  [target-id copy-id]
  (let [;; the rows of the target and of the copy, which is marked already when it is linked again
        fields  #(mdb.worktree/with-all-worktrees-scope
                   (t2/select [:model/Field :id :name :parent_id :base_type :database_type :database_position]
                              :table_id % {:order-by [[:id :asc]]}))
        targets (remove :parent_id (fields target-id))
        by-name (merge (into {} (map (juxt (comp u/lower-case-en :name) :id)) targets)
                       (into {} (map (juxt :name :id)) targets))
        matched (into #{} (keep (fn [{:keys [name parent_id]}]
                                  (when-not parent_id
                                    (or (by-name name) (by-name (u/lower-case-en name))))))
                      (fields copy-id))
        mark    {:remapping_worktree_id (mdb.worktree/copies-worktree-id)}]
    ;; in the scope of every worktree, which alone writes the link columns of a row
    (mdb.worktree/with-all-worktrees-scope
      (doseq [{:keys [id name base_type database_type database_position]} targets
              :when (not (matched id))]
        (t2/insert! :metabase_field {:table_id          copy-id
                                     :name              name
                                     :display_name      name
                                     :base_type         (u/qualified-name base_type)
                                     :database_type     database_type
                                     :database_position database_position
                                     :active            false
                                     :created_at        [:now]
                                     :updated_at        [:now]}))
      (t2/update! :metabase_table :id copy-id (assoc mark :remapping_target_table_id target-id))
      (doseq [{:keys [id name parent_id]} (fields copy-id)]
        (t2/update! :metabase_field :id id (assoc mark
                                                  :remapping_target_field_id (when-not parent_id
                                                                               (or (by-name name)
                                                                                   (by-name (u/lower-case-en name))))))))))

(defn link-tables!
  "Insert a remapping of the worktree of this thread that links `target` to `copy`, two Tables of one Database, mark
  the rows of the copy and of the Fields that it has now as a link does, and return its id. The remapping goes with the
  Database, and the marks with the rows."
  [target copy]
  (u/prog1 (t2/insert-returning-pk! :table_remapping {:database_id     (:db_id target)
                                                      :from_db         ""
                                                      :from_schema     (or (:schema target) "")
                                                      :from_table_name (:name target)
                                                      :to_db           ""
                                                      :to_schema       (or (:schema copy) "")
                                                      :to_table_name   (:name copy)
                                                      :from_table_id   (:id target)
                                                      :to_table_id     (:id copy)
                                                      :synced_at       [:now]
                                                      :created_at      [:now]})
    (link-rows! (:id target) (:id copy))))
