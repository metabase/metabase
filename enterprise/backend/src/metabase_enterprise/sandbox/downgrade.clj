(ns metabase-enterprise.sandbox.downgrade
  "Takes sandboxes back to the shape of the version before sandbox questions, before `migrate down` removes sandbox
  questions."
  (:require
   [metabase-enterprise.sandbox.db :as sandbox.db]
   [metabase-enterprise.sandbox.models.sandbox :as sandbox]
   [metabase.app-db.core :as mdb]
   [metabase.collections.core :as collections]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.permissions.core :as perms]
   [metabase.queries.core :as queries]
   [metabase.queries.models.card :as queries.card]
   [metabase.request.core :as request]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private sandbox-question-changesets
  #{"c7qmdr" "sqh4xa" "sqk9fb" "sqn2we" "bkgnzj" "uhzm3w" "sqd1rc" "sqd2ra"})

(def ^:private no-differences
  {:changed #{}, :added #{}, :dropped #{}})

(defn- copy-outcome
  [differences source-id]
  (if-let [error (:error differences)]
    {:action :block, :reason (or (:reason (ex-data error)) :unexpected-error), :message (ex-message error)}
    (if (= no-differences differences)
      {:action :restore, :card_id source-id}
      {:action :block, :reason :changed})))

(defn- block-archived-sources
  [sandboxes]
  (let [restored? (comp #{:restore} :action :outcome)
        archived  (into #{}
                        (comp (filter :archived) (map :id))
                        (vals (sandbox.db/card-rows-by-ids
                               (into [] (comp (filter restored?) (map (comp :card_id :outcome)) (distinct)) sandboxes))))]
    (mapv (fn [sandbox]
            (cond-> sandbox
              (and (restored? sandbox) (archived (:card_id (:outcome sandbox))))
              (assoc :outcome {:action :block, :reason :archived-question})))
          sandboxes)))

(defn- block-mismatched-columns
  [sandboxes]
  (let [restored   (for [{id :id, table-id :table_id, outcome :outcome} sandboxes
                         :when (= :restore (:action outcome))]
                     {:id id, :table_id table-id, :card_id (:card_id outcome)})
        id->error  (sandbox/column-check-errors restored)]
    (mapv (fn [sandbox]
            (if-let [error (id->error (:id sandbox))]
              (assoc sandbox :outcome (if (= 400 (:status-code (ex-data error)))
                                        {:action :block, :reason :column-types-mismatch}
                                        {:action :block, :reason :unexpected-error, :message (ex-message error)}))
              sandbox))
          sandboxes)))

(defn- outcomes
  [collection-id]
  (let [sandboxes            (sandbox.db/sandboxes)
        card-id->origin      (sandbox.db/card-origins (vec (keep :card_id sandboxes)))
        failed?              (comp some? :upgrade_failure)
        top-id               (fn [{card-id :card_id}]
                               (when (and card-id (= collection-id (:collection_id (card-id->origin card-id))))
                                 card-id))
        card-id->differences (queries/fresh-copy-differences
                              (into [] (comp (remove failed?) (keep top-id) (distinct)) sandboxes))]
    (block-mismatched-columns
     (block-archived-sources
      (mapv (fn [sandbox]
              (assoc sandbox :outcome (cond
                                        (failed? sandbox) {:action :block, :reason :upgrade-failed}
                                        (top-id sandbox)  (copy-outcome (card-id->differences (top-id sandbox))
                                                                        (:source_question_id
                                                                         (card-id->origin (top-id sandbox))))
                                        :else             {:action :keep})))
            sandboxes)))))

(defn- do-as-admin-in-default-worktree [f]
  (mdb/with-default-worktree-scope
    (request/as-admin
      (when-let [collection-id (collections/sandbox-questions-collection-id)]
        (f collection-id)))))

(mr/def ::blocked-sandbox
  [:map {:closed true}
   [:id       ::lib.schema.id/sandbox]
   [:group_id ms/PositiveInt]
   [:table_id ::lib.schema.id/table]
   [:reason   :keyword]])

(mu/defn sandboxes-to-block :- [:sequential ::blocked-sandbox]
  "The sandboxes, in id order, that [[downgrade-sandboxes!]] would remove with their group's access to their table
  blocked, each with the reason:

  - `:upgrade-failed`: the upgrade could not copy its card
  - `:no-source-question`: its query was not copied from a saved question
  - `:changed`: its sandbox questions differ from a fresh copy of its source question
  - `:archived-question`: its source question is archived
  - `:column-types-mismatch`: the columns of its source question no longer match its Table
  - `:unexpected-error`: the check of those columns failed, for example because the driver of its Database is missing

  or why its source question, or a question that it reads at any depth, cannot be copied:

  - `:missing-question`: that question does not exist
  - `:circular-reference`: those questions read each other in a cycle
  - `:missing-snippet`: a snippet tag names no snippet, or a snippet that does not exist
  - `:circular-snippet`: a snippet refers to itself
  - `:snippet-limit`: the inlined snippets are too many, or make the SQL too long
  - `:snippet-changes-template`: a snippet changes the tags or optional clauses of the SQL it is inlined into
  - `:malformed-template`: the SQL template cannot be parsed
  - `:undefined-card-tag`: a tag names a question the query does not define
  - `:invalid-segment-or-measure`: a segment or measure cannot be inlined
  - `:unexpected-error`: any other error"
  []
  (or (do-as-admin-in-default-worktree
       (fn [collection-id]
         (into []
               (keep (fn [{:keys [id group_id table_id outcome]}]
                       (when (= :block (:action outcome))
                         {:id id, :group_id group_id, :table_id table_id, :reason (:reason outcome)})))
               (outcomes collection-id))))
      []))

(defn- block-tables!
  [sandboxes]
  (let [table-id->db-id (sandbox.db/table-database-ids (mapv :table_id sandboxes))]
    (doseq [[[group-id _db-id] group-sandboxes] (group-by (juxt :group_id (comp table-id->db-id :table_id)) sandboxes)]
      (perms/set-table-permissions! group-id :perms/view-data (zipmap (map :table_id group-sandboxes) (repeat :blocked))))))

(defn- block-and-remove!
  [sandboxes]
  (when (seq sandboxes)
    (doseq [{:keys [id group_id table_id outcome]} sandboxes]
      (log/warnf "Downgrade: sandbox %d of group %d on table %d is removed and the group's access to the table is blocked (%s)%s"
                 id group_id table_id (name (:reason outcome)) (if-let [m (:message outcome)] (str ": " m) "")))
    (block-tables! sandboxes)
    (sandbox/delete-sandboxes! (mapv :id sandboxes))))

(defn- restore!
  [sandboxes]
  (when (seq sandboxes)
    (log/infof "Downgrade: %d sandbox(es) read their source question again" (count sandboxes))
    (sandbox/update-sandboxes! (mapv (fn [{:keys [id outcome]}] {:id id, :card_id (:card_id outcome)}) sandboxes))))

(defn- delete-sandbox-questions!
  [collection-id]
  (when-let [card-ids (seq (sandbox.db/collection-card-ids collection-id))]
    (queries.card/delete-cards! (vec card-ids) {:writer :cascade})))

(defn downgrade-sandboxes!
  "Take each sandbox back to the shape of the version before sandbox questions. A sandbox whose sandbox questions equal
  a fresh copy of its source question, whose source question is not archived, and whose source question's columns
  match its Table, reads that question again. Every other sandbox that reads sandbox questions, and every failed
  sandbox, is removed, and its group's access to its table is blocked; [[sandboxes-to-block]] lists them. Then every
  sandbox question is deleted. A sandbox that reads no sandbox question and did not fail is left as it is."
  []
  (do-as-admin-in-default-worktree
   (fn [collection-id]
     (t2/with-transaction [_conn]
       (let [by-action (group-by (comp :action :outcome) (outcomes collection-id))]
         (block-and-remove! (:block by-action))
         (restore! (:restore by-action))
         (delete-sandbox-questions! collection-id)
         nil)))))

(defmethod mdb/before-rollback! ::downgrade-sandboxes
  [_hook-name changeset-ids]
  (when (some sandbox-question-changesets changeset-ids)
    (downgrade-sandboxes!)))
