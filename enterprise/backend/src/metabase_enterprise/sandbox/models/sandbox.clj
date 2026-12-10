(ns metabase-enterprise.sandbox.models.sandbox
  "Model definition for sandboxes, aka Group Table Access Policies (old name). A sandbox is used to control access to a
  certain Table for a certain PermissionsGroup. Whenever a member of that group attempts to query the Table in question,
  a Saved Question specified by the GTAP is instead used as the source of the query.

  See documentation in [[metabase.permissions.models.permissions]] for more information about the Metabase permissions
  system."
  (:require
   [clojure.set :as set]
   [medley.core :as m]
   [metabase-enterprise.sandbox.db :as sandbox.db]
   [metabase-enterprise.sandbox.dependencies :as sandbox.dependencies]
   [metabase-enterprise.sandbox.questions :as sandbox.questions]
   [metabase-enterprise.sandbox.schema :as sandbox.schema]
   [metabase.api.common :as api]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.audit-app.core :as audit]
   [metabase.collections.core :as collections]
   [metabase.dependencies.core :as dependencies]
   [metabase.driver.util :as driver.u]
   [metabase.events.core :as events]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.queries.core :as queries]
   [metabase.queries.models.card :as queries.card]
   [metabase.queries.schema :as queries.schema]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.query-processor.schema :as qp.schema]
   [metabase.request.core :as request]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.warehouses.models.database :as database]
   [methodical.core :as methodical]
   [toucan2.core :as t2]
   [toucan2.tools.before-update :as t2.before-update]))

(set! *warn-on-reflection* true)

;;; --------------------------------------------------- Definition ---------------------------------------------------

(methodical/defmethod t2/table-name :model/Sandbox [_model] :sandboxes)

(doto :model/Sandbox
  (derive :metabase/model)
  ;;; only admins can work with sandboxes
  (derive ::mi/read-policy.superuser)
  (derive ::mi/write-policy.superuser))

(t2/deftransforms :model/Sandbox
  {:attribute_remappings sandbox.schema/attribute-remappings-transform
   :upgrade_failure      sandbox.schema/upgrade-failure-transform})

;;; ----------------------------------------------------- Hooks ------------------------------------------------------

(defn table-field-names->cols
  "Return a mapping of field names to corresponding cols for the table with `table-id` of the database with
  `database-id`."
  [database-id table-id]
  (into {} (for [col (request/as-admin
                       (qp.preprocess/query->expected-cols
                        {:database database-id
                         :type     :query
                         :query    {:source-table table-id}}))]
             [(:name col) col])))

(mu/defn check-column-types-match
  "Assert that the base type of `col`, returned by a GTAP source query, matches the base type of `table-col`, a column
  from the original Table being sandboxed."
  [col       :- [:or
                 ::lib.schema.metadata/column
                 ::qp.schema/result-metadata.column]
   table-col :- [:maybe [:or
                         ::lib.schema.metadata/column
                         ::qp.schema/result-metadata.column]]]
  ;; These errors might get triggered by API endpoints or by the QP (this code is used in the
  ;; `sandboxing` middleware). So include `:type` and `:status-code` information in the ExceptionInfo
  ;; data so it can be passed along if applicable.
  (when-let [table-col-base-type ((some-fn :base-type :base_type) table-col)]
    (let [col-base-type ((some-fn :base-type :base_type) col)]
      (when-not (isa? col-base-type table-col-base-type)
        (let [msg (tru "Sandbox Questions can''t return columns that have different types than the Table they are sandboxing.")]
          (throw (ex-info msg
                          {:type                 qp.error-type/bad-configuration
                           :status-code          400
                           :access-policy-error? true
                           :message              msg
                           :new-col              col
                           :expected             table-col-base-type
                           :actual               (:base_type col)
                           :response/keys        #{:expected :actual}})))))))

(defn- table-cols-once
  "A function of a Database id and a Table id that returns [[table-field-names->cols]] of them, computing it once for
  each Table, for the checks of one write."
  []
  (memoize (fn [database-id table-id] (table-field-names->cols database-id table-id))))

(mu/defn- check-columns-match-table-cols
  "Throws a 400 when a column of `result-metadata-columns` has a base type that does not derive from that of the
  same-named column of `table-cols`, the columns of a Table by name, ignoring columns the Table lacks."
  [table-cols              :- [:map-of :string :map]
   result-metadata-columns :- [:maybe ::queries.schema/card.result-metadata]]
  (doseq [col   result-metadata-columns
          :let  [table-col (get table-cols (:name col))]
          :when table-col]
    (check-column-types-match col table-col)))

(defn- columns-check-inputs
  "The result metadata of the Cards and the Database ids of the Tables of those of the sandbox `rows` that have a Card,
  each read once, as `[card-id->result-metadata table-id->database-id table-cols]`, `table-cols` being
  a [[table-cols-once]] function."
  [rows]
  (if-let [rows (not-empty (filterv :card_id rows))]
    [(sandbox.db/cards-result-metadata (mapv :card_id rows))
     (sandbox.db/table-database-ids (mapv :table_id rows))
     (table-cols-once)]
    [{} {} (table-cols-once)]))

(defn- check-sandbox-columns
  "Throws a 400 when the Card of the sandbox `row` returns columns whose types differ from those of its Table, given the
  inputs [[columns-check-inputs]] read."
  [[card-id->result-metadata table-id->database-id table-cols] {card-id :card_id, table-id :table_id}]
  (when card-id
    (when-let [result-metadata (not-empty (card-id->result-metadata card-id))]
      (check-columns-match-table-cols (table-cols (table-id->database-id table-id) table-id) result-metadata))))

(t2/define-before-update :model/Sandbox
  [sandbox]
  (let [changes (t2/changes sandbox)]
    (when (contains? changes :table_id)
      (throw (ex-info (tru "You cannot change the table of a sandbox.")
                      {:id (:id sandbox), :status-code 400})))
    (when (contains? changes :group_id)
      (throw (ex-info (tru "You cannot change the group of a sandbox.")
                      {:id (:id sandbox), :status-code 400})))
    sandbox))

;;; --------------------------------------------- Sandbox dependency set ---------------------------------------------

(defn- sandbox-dependency-set
  "The sandbox dependency set: every Card, snippet, Segment, and Measure some sandbox's policy reads at any depth, as a
  map of entity kind (`:card`, `:snippet`, `:segment`, `:measure`) to ids. The Cards sandboxes name directly are in
  `:card` alongside everything those Cards read."
  []
  ;; Each Card gets its own walk because the metadata provider is scoped to a single Database, and sandboxing Cards span
  ;; Databases. A possible future optimization: Cards, Segments, and Measures belong to one Database, so a check on one
  ;; of those could walk only the sandboxing Cards on the same Database. Snippets are not tied to a Database, so a
  ;; snippet check would still need every sandboxing Card.
  (let [cards (sandbox.db/sandboxing-cards)]
    (-> (transduce (keep (fn [{:keys [dataset_query database_id]}]
                           (when (seq dataset_query)
                             (lib/all-referenced-entity-ids-recursive
                              (lib/query (lib-be/application-database-metadata-provider database_id) dataset_query)))))
                   (completing (partial merge-with set/union))
                   {:card (into #{} (map :id) cards), :snippet #{}, :segment #{}, :measure #{}}
                   cards)
        (select-keys [:card :snippet :segment :measure]))))

(defn- non-admin-affects-sandboxing-with-any?
  "Whether the current user is a non-admin and one of the `entity-kind` (`:card`, `:snippet`, `:segment`, or `:measure`)
  entities with `ids` is in the sandbox dependency set, which is computed once for all of them."
  [entity-kind ids]
  (boolean (and (seq ids)
                api/*current-user-id*
                (not api/*is-superuser?*)
                (some (get (sandbox-dependency-set) entity-kind) ids))))

(defn- non-admin-affects-sandboxing?
  "Whether the current user is a non-admin and the `entity-kind` entity with `id` is in the sandbox dependency set."
  [entity-kind id]
  (non-admin-affects-sandboxing-with-any? entity-kind (when id [id])))

(defenterprise pre-update-check-sandboxes-constraints
  "Throws when a change of the result metadata of any of `card-changes`, `[stored-card changes]` pairs, gives a Card
  result metadata that no longer matches the Tables of the sandboxes that use it, with the sandboxes and their Tables
  read together."
  :feature :sandboxes
  [card-changes]
  (let [checked               (filterv (fn [[_ changes]] (contains? changes :result_metadata)) card-changes)
        id->sandboxes         (sandbox.db/sandboxes-using-cards (mapv (comp :id first) checked))
        table-ids             (into [] (comp cat (map :table_id)) (vals id->sandboxes))
        table-id->database-id (if (seq table-ids) (sandbox.db/table-database-ids table-ids) {})]
    (doseq [[{card-id :id original-result-metadata :result_metadata} {new-result-metadata :result_metadata}] checked
            :let [gtaps-using-this-card (not-empty (get id->sandboxes card-id))]
            :when gtaps-using-this-card
            :when (not= original-result-metadata new-result-metadata)
            {table-id :table_id} gtaps-using-this-card]
      (try
        (check-columns-match-table-cols (table-field-names->cols (table-id->database-id table-id) table-id)
                                        new-result-metadata)
        (catch clojure.lang.ExceptionInfo e
          (throw (ex-info (str (tru "Cannot update Card: Card is used for Sandboxing, and updates would violate sandbox rules.")
                               " "
                               (.getMessage e))
                          (ex-data e)
                          e)))))))

(defenterprise sandboxes-allow-result-metadata-write?
  "Whether sandboxing lets the current user store result metadata for the Card with `card-id`: only an admin may for one
  in the sandbox dependency set."
  :feature :sandboxes
  [card-id]
  (not (non-admin-affects-sandboxing? :card card-id)))

(defenterprise sandboxes-allow-card-update?
  "Whether sandboxing lets the current user apply `changes`, the `:dataset_query`, `:archived` or `:result_metadata` of
  a Card that really change, to a Card: only an admin may change them on one in the sandbox dependency set."
  :feature :sandboxes
  [{card-id :id} changes]
  (not (and (some #(contains? changes %) [:dataset_query :archived :result_metadata])
            (non-admin-affects-sandboxing? :card card-id))))

(defenterprise sandboxes-allow-cards-update?
  "Whether sandboxing lets the current user change the `:dataset_query`, `:archived` or `:result_metadata` of every one
  of `cards`: only an admin may when one of them is in the sandbox dependency set."
  :feature :sandboxes
  [cards]
  (not (non-admin-affects-sandboxing-with-any? :card (keep :id cards))))

(defenterprise sandboxes-allow-card-delete?
  "Whether sandboxing lets the current user delete a Card: only an admin may delete one in the sandbox dependency set."
  :feature :sandboxes
  [{card-id :id}]
  (not (non-admin-affects-sandboxing? :card card-id)))

(defenterprise sandboxes-allow-snippet-update?
  "Whether sandboxing lets the current user apply `changes` to a snippet: only an admin may change the `:content`,
  `:name` or `:archived` of one in the sandbox dependency set."
  :feature :sandboxes
  [{snippet-id :id} changes]
  (not (and (some #(contains? changes %) [:content :name :archived])
            (non-admin-affects-sandboxing? :snippet snippet-id))))

(defenterprise sandboxes-allow-snippets-update?
  "Whether sandboxing lets the current user apply `changes` to every one of `snippets`: only an admin may change the
  `:content`, `:name` or `:archived` of one in the sandbox dependency set."
  :feature :sandboxes
  [snippets changes]
  (not (and (some #(contains? changes %) [:content :name :archived])
            (non-admin-affects-sandboxing-with-any? :snippet (keep :id snippets)))))

(defenterprise sandboxes-allow-segment-update?
  "Whether sandboxing lets the current user apply `changes` to a Segment: only an admin may change the `:definition`
  or `:archived` of one in the sandbox dependency set."
  :feature :sandboxes
  [{segment-id :id} changes]
  (not (and (some #(contains? changes %) [:definition :archived])
            (non-admin-affects-sandboxing? :segment segment-id))))

(defenterprise sandboxes-allow-measure-update?
  "Whether sandboxing lets the current user apply `changes` to a Measure: only an admin may change the `:definition`
  or `:archived` of one in the sandbox dependency set."
  :feature :sandboxes
  [{measure-id :id} changes]
  (not (and (some #(contains? changes %) [:definition :archived])
            (non-admin-affects-sandboxing? :measure measure-id))))

;;; ----------------------------------------------- Permissions graph ------------------------------------------------

(defn- merge-sandbox-into-graph
  "Merges a single sandboxing policy into the permissions graph. Adjusts permissions at the database or schema level,
  ensuring table-level permissions are set appropriately."
  [graph group-id table-id db-id schema perm-location sandbox-value]
  (let [db-path (concat [group-id db-id] perm-location)
        db-perm (get-in graph db-path)
        schema-perm (get db-perm schema)
        default-table-perm (cond
                             (keyword? db-perm)     db-perm
                             (keyword? schema-perm) schema-perm)
        ;; If perms were set at the database or schema-level before, we might need to add granular values for all tables
        ;; in the database or schema, so they show correctly in the UI.
        tables (when (or (keyword? db-perm) (keyword? schema-perm))
                 (sandbox.db/tables-of-database db-id (keyword? schema-perm) schema))
        ;; Remove the overarching database or schema permission so that we can add the granular table-level permissions
        graph (cond
                (and tables (keyword? db-perm))
                (m/dissoc-in graph db-path)

                (and tables (keyword? schema-perm))
                (m/dissoc-in graph (concat db-path [(or schema "")]))

                :else
                graph)
        ;; Apply granular permissions to each table
        granular-graph (if tables
                         (reduce (fn [g {:keys [id schema]}]
                                   (assoc-in g (concat db-path [(or schema "") id]) default-table-perm))
                                 graph
                                 tables)
                         graph)]
    ;; Set `:segmented` (aka sandboxed) permissions for the target table
    (assoc-in granular-graph
              (concat db-path [(or schema "") table-id])
              sandbox-value)))

(defenterprise add-sandboxes-to-permissions-graph
  "Augments a provided permissions graph with active sandboxing policies."
  :feature :sandboxes
  [graph & {:keys [group-ids group-id db-id audit?]}]
  (let [sandboxes (sandbox.db/sandboxes-with-table-info group-id group-ids db-id (when-not audit? audit/audit-db-id))]
    ;; Incorporate each sandbox policy into the permissions graph.
    (reduce (fn [acc {:keys [group_id table_id db_id schema]}]
              (merge-sandbox-into-graph acc group_id table_id db_id schema [:view-data] :sandboxed))
            graph
            sandboxes)))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(defn- check-same-database
  "Throws a 400 with the `:reason` `:other-database` when `database-id`, that of the query of a Sandbox, is not
  `table-database-id`, that of its Table."
  [database-id table-database-id]
  (when (and database-id table-database-id (not= database-id table-database-id))
    (throw (queries/refusal :other-database (tru "The query of a sandbox must be on the database of its table.") {}))))

(defn- check-saved-question-sandboxing
  "Throws a 400 with the `:reason` `:saved-question-sandboxing-unsupported` when the Database with `database-id` does
  not support `:saved-question-sandboxing`."
  [database-id]
  (when-let [db (some-> database-id lib-be/application-database-metadata-provider lib.metadata/database)]
    (when-not (driver.u/supports? (:engine db) :saved-question-sandboxing db)
      (throw (queries/refusal :saved-question-sandboxing-unsupported
                              (tru "Sandboxing with a saved question is not enabled for this database.")
                              {})))))

(defn- check-sandbox-cards
  "Throws a 400 unless every Sandbox of `rows`, each with its `:table_id` when it has one, satisfies these rules:

  - its Card is of the default worktree, since every worktree shares the Sandboxes
  - its Card is on the Database of its Table"
  [rows]
  (when-let [rows (not-empty (filterv :card_id rows))]
    (let [card-id->database-id  (sandbox.db/default-worktree-card-database-ids (mapv :card_id rows))
          table-ids             (into [] (keep :table_id) rows)
          table-id->database-id (if (seq table-ids) (sandbox.db/table-database-ids table-ids) {})]
      (when-not (every? (comp card-id->database-id :card_id) rows)
        (throw (ex-info (tru "A sandbox can only use a Card of the default worktree.") {:status-code 400})))
      (doseq [{:keys [card_id table_id]} rows]
        (check-same-database (card-id->database-id card_id) (table-id->database-id table_id))))))

(defn- check-new-sandboxes
  "Throws a 400 unless every row of `rows` satisfies these rules, with the refusal of the first row that breaks one:

  - its Card is of the default worktree, and on the Database of its Table
  - its Card's columns match its Table"
  [rows]
  (check-sandbox-cards rows)
  (let [inputs (columns-check-inputs rows)]
    (run! #(check-sandbox-columns inputs %) rows)))

(defn- remove-native-access-of-groups!
  "Take native query access away from the group of each of `rows` on the Database of its Table where it has it, and
  return the rows, with the Databases and permissions of all rows read once and written together."
  [rows]
  (when-let [pairs (not-empty (into [] (comp (map (juxt :group_id :table_id)) (distinct)) rows))]
    (let [table-id->db-id (sandbox.db/table-database-ids (mapv second pairs))
          pairs           (filterv (comp table-id->db-id second) pairs)
          pair->value     (perms/group-table-permissions pairs :perms/create-queries table-id->db-id)]
      (perms/set-database-permissions! (into []
                                             (comp (filter #(= :query-builder-and-native (pair->value %)))
                                                   (map (fn [[group-id table-id]] [group-id (table-id->db-id table-id)])))
                                             pairs)
                                       :perms/create-queries
                                       :query-builder)))
  rows)

(mu/defn create-sandboxes! :- [:sequential ::sandbox.schema/sandbox]
  "Insert the Sandbox `rows` in one transaction and return them in order, publishing their create event; a Card whose
  columns do not match the Table is a 400, and the group loses native query access to the Database of the Table where
  it has it."
  [rows :- [:sequential ::sandbox.schema/sandbox.create]]
  (mdb/create-batched! :model/Sandbox rows
                       {:before-create (fn [rows]
                                         (check-new-sandboxes rows)
                                         (remove-native-access-of-groups! rows))
                        :after-create  #(events/publish-event! :event/sandbox-create (events/create-event %))}))

(defn- check-sandbox-updates
  "Throws a 400 unless every row of `updates` whose Sandbox `id->stored` holds satisfies these rules, with the refusal
  of the first row that breaks one, in this order for each:

  - a new Card is of the default worktree, and on the Database of the Table of the Sandbox
  - a new Card's columns match the Table of the Sandbox
  - the Sandbox keeps its Table and its group"
  [updates id->stored]
  (check-sandbox-cards (mapv #(merge (select-keys (id->stored (:id %)) [:table_id]) %) updates))
  (let [card-changed? (fn [{id :id :as row}]
                        (when-let [before (id->stored id)]
                          (and (contains? row :card_id) (not= (:card_id row) (:card_id before)))))
        inputs        (columns-check-inputs (for [{id :id :as row} updates
                                                  :when (card-changed? row)]
                                              (merge (id->stored id) (dissoc row :id))))]
    (doseq [{id :id :as row} updates
            :let [before  (id->stored id)
                  changes (dissoc row :id)]
            :when before]
      (when (card-changed? row)
        (check-sandbox-columns inputs (merge before changes)))
      (t2.before-update/before-update :model/Sandbox (merge before changes)))))

(mu/defn update-sandboxes! :- :nil
  "Apply `updates`, each the id of a Sandbox and the columns to set, in one transaction, publishing their update event;
  a new Card whose columns do not match the Table is a 400, the refusal of the first refused row being the one thrown."
  [updates :- [:sequential ::sandbox.schema/sandbox.update]]
  (mdb/update-batched! :model/Sandbox updates
                       {:before-update check-sandbox-updates
                        :reread?       true
                        :after-update  (fn [updates id->stored id->updated]
                                         (events/publish-event! :event/sandbox-update
                                                                (events/update-event id->stored updates {:objects id->updated})))}))

(mu/defn delete-sandboxes! :- :nil
  "Delete the Sandboxes with `sandbox-ids` and then their sandbox questions in one transaction, publishing the delete
  event of the Sandboxes."
  [sandbox-ids :- [:sequential ::lib.schema.id/sandbox]]
  (t2/with-transaction [_conn]
    (let [question-ids (sandbox.db/sandbox-question-ids sandbox-ids)]
      (mdb/delete-batched! :model/Sandbox sandbox-ids
                           {:before-delete #(events/publish-event! :event/sandbox-delete (events/delete-event %))})
      (when (seq question-ids)
        (queries.card/delete-cards! question-ids {:writer :cascade}))
      nil)))

(defenterprise check-cards-not-sandbox-cards
  "Throws a 400 when one of the Cards with `card-ids` is the card of a Sandbox, which goes only with the Sandbox.
  `:feature :none`, so that a Sandbox stays even while the `:sandboxes` feature is unavailable."
  :feature :none
  [card-ids]
  (when-let [card-id (first (filter (sandbox.db/sandboxes-using-cards card-ids) card-ids))]
    (throw (ex-info (tru "Card {0} is the question of a sandbox; delete the sandbox instead." card-id)
                    {:status-code 400 :card-id card-id}))))

(methodical/defmethod events/publish-event! ::delete-sandboxes-of-groups
  "Deletes the Sandboxes of deleted groups through [[delete-sandboxes!]], before the groups' rows, so that their
  sandbox questions go with them."
  [_topic {:keys [changes]}]
  (when-let [sandbox-ids (not-empty (sandbox.db/sandbox-ids-of-groups (mapv (comp :id :previous-object) changes)))]
    (delete-sandboxes! sandbox-ids)))

(events/derive! :event/group-delete ::delete-sandboxes-of-groups)

(defmethod database/delete-for-databases! :model/Sandbox
  [_model databases]
  (when-let [sandbox-ids (not-empty (sandbox.db/sandbox-ids-of-databases (mapv :id databases)))]
    (delete-sandboxes! sandbox-ids)))

(defn- in-input-order
  "The stored Sandboxes `id->sandbox` of the `sandboxes` with an `:id` and the `created` ones of those without, in the
  order of `sandboxes`."
  [sandboxes id->sandbox created]
  (first
   (reduce (fn [[results created] sandbox]
             (if-let [id (:id sandbox)]
               [(conj results (id->sandbox id)) created]
               [(conj results (first created)) (rest created)]))
           [[] created]
           sandboxes)))

(defn- new-top-question
  [{:keys [query table_id group_id source_question_id] ::keys [result-metadata inferred]} card-type creator-id]
  (m/assoc-some
   {:name                   (tru "Query of the sandbox of table {0} for group {1}" (str table_id) (str group_id))
    :type                   card-type
    :display                :table
    :visualization_settings {}
    :dataset_query          query
    :database_id            (:database query)
    :collection_id          (collections/sandbox-questions-collection-id)
    :creator_id             creator-id
    :source_question_id     source_question_id}
   :result_metadata (or result-metadata inferred)))

(defn- top-question-update
  [top write card-type]
  (let [new-source? (contains? write :source_question_id)
        model?      (= :model (if new-source? card-type (:type top)))]
    (cond-> (m/assoc-some {:id (:id top), :dataset_query (:query write)}
                          :result_metadata (or (::result-metadata write) (when-not model? (::inferred write))))
      new-source? (assoc :source_question_id (:source_question_id write)
                         :type               card-type))))

(defn- save-top-questions!
  "Returns the id of the top sandbox question of each of `writes` that gives a query, by the index of the write. A top
  sandbox question takes the type of the source question its write names, and is a plain question otherwise, and the
  columns `index->columns` holds for its write as its result metadata. A new one, and one that is not a model, takes
  those of `index->inferred` otherwise; an edited model keeps the edits of its columns that still apply."
  [writes id->stored index->inferred index->columns creator-id]
  (let [queried   (into []
                        (keep-indexed (fn [i write]
                                        (when (map? (:query write))
                                          [i (m/assoc-some write
                                                           ::result-metadata (index->columns i)
                                                           ::inferred        (index->inferred i))])))
                        writes)
        card-ids  (into []
                        (comp (mapcat (fn [[_ write]] [(:card_id (id->stored (:id write))) (:source_question_id write)]))
                              (remove nil?)
                              (distinct))
                        queried)
        id->card  (if (seq card-ids) (sandbox.db/card-rows-by-ids card-ids) {})
        own-top   (fn [write]
                    (let [sandbox-id (:id write)
                          card       (id->card (:card_id (id->stored sandbox-id)))]
                      (when (and card (= sandbox-id (:sandbox_id card)))
                        (:id card))))
        card-type (fn [write]
                    (or (:type (id->card (:source_question_id write))) :question))
        updates   (for [[_ write] queried
                        :let [top-id (own-top write)]
                        :when top-id]
                    (top-question-update (id->card top-id) write (card-type write)))
        news      (filterv (comp nil? own-top second) queried)
        created   (when (seq news)
                    (queries.card/create-cards! (mapv (fn [[_ write]]
                                                        (new-top-question (merge (id->stored (:id write)) write)
                                                                          (card-type write)
                                                                          creator-id))
                                                      news)
                                                {:writer :sandbox}))]
    (when (seq updates)
      (queries.card/update-cards! (vec updates) {:writer :sandbox}))
    (merge (into {} (keep (fn [[i write]] (when-let [top-id (own-top write)] [i top-id]))) queried)
           (zipmap (map first news) (map :id created)))))

(defn- save-slow-columns!
  "Saves the columns of each top sandbox question of `index->top` whose native query was still running when the save
  began, once they are there and the save has committed. `index->native` is what [[native-query-columns]] returned."
  [index->top index->native]
  (when-let [top->future (not-empty (into {}
                                          (keep (fn [[i {:keys [metadata-future]}]]
                                                  (when metadata-future
                                                    [(index->top i) metadata-future])))
                                          index->native))]
    (queries.card/save-metadata-async!
     (mapv (fn [[id card]] {:card card, :future (top->future id)})
           (sandbox.db/card-rows-by-ids (vec (keys top->future)))))))

(defn- sandbox-update
  [write top-id]
  (let [changes (cond-> (select-keys write [:id :attribute_remappings])
                  (contains? write :query) (assoc :card_id top-id :upgrade_failure nil))]
    (when (< 1 (count changes))
      changes)))

(defn- own-sandbox-questions!
  [sandbox-id->kept]
  (when (seq sandbox-id->kept)
    (let [owned   (group-by :sandbox_id (sandbox.db/sandbox-questions-of-sandboxes (vec (keys sandbox-id->kept))))
          owned?  (fn [sandbox-id id] (some #(= id (:id %)) (owned sandbox-id)))
          claims  (for [[sandbox-id kept] sandbox-id->kept
                        id    (sort kept)
                        :when (not (owned? sandbox-id id))]
                    {:id id, :sandbox_id sandbox-id})
          dropped (for [[sandbox-id kept] sandbox-id->kept
                        {:keys [id]} (owned sandbox-id)
                        :when (not (contains? kept id))]
                    id)]
      (when (seq claims)
        (queries.card/update-cards! (vec claims) {:writer :cascade}))
      (when (seq dropped)
        (queries.card/delete-cards! (vec dropped) {:writer :cascade})))))

(defn- stored-columns
  "The stored result metadata of the first of `cards` whose query is `query`, or was when `query` was copied from it,
  nil when none is or has metadata. `original->copy` holds the ids of the snapshots `query` reads by their originals'."
  [query cards original->copy]
  (some (fn [card]
          (when (and (seq (:result_metadata card))
                     (or (queries/query-of-card? query card {})
                         (queries/query-of-card? query card original->copy)))
            (:result_metadata card)))
        cards))

(defn- check-top-question-columns
  "Throws a 400 unless the query of each of `writes` that gives one is on the Database of its Table, that Database
  supports `:saved-question-sandboxing`, and the query returns columns that match those of its Table. Returns the
  columns it checked, by the index of the write: `:index->inferred` and, for a query whose columns cannot be inferred,
  `:index->stored`.

  The columns of an MBQL query are inferred. Those of a native query are checked here only when it is the query of
  the current top sandbox question or of the source question the write names, and that Card has stored result
  metadata. Otherwise a native query is checked when the write saves the top sandbox question, from the result
  metadata computed for it, if that is ready before the write ends; if it is not, the first run of the Sandbox fails
  when its columns do not match."
  [writes id->stored]
  (let [queried               (into [] (keep-indexed (fn [i write] (when (map? (:query write)) [i write]))) writes)
        table-id              (fn [write] (or (:table_id write) (:table_id (id->stored (:id write)))))
        candidate-ids         (fn [write] (keep identity [(:card_id (id->stored (:id write))) (:source_question_id write)]))
        card-ids              (into [] (comp (mapcat (comp candidate-ids second)) (distinct)) queried)
        id->card              (if (seq card-ids) (sandbox.db/card-rows-by-ids card-ids) {})
        read-ids              (into [] (comp (mapcat (comp lib/all-source-card-ids :query second)) (distinct)) queried)
        id->read              (if (and (seq read-ids) (seq card-ids)) (sandbox.db/card-rows-by-ids read-ids) {})
        original->copy        (fn [query]
                                (into {}
                                      (comp (keep id->read) (filter :source_question_id) (map (juxt :source_question_id :id)))
                                      (lib/all-source-card-ids query)))
        table-id->database-id (if (seq queried) (sandbox.db/table-database-ids (mapv (comp table-id second) queried)) {})
        table-cols            (table-cols-once)]
    (reduce (fn [checked [i {:keys [query] :as write}]]
              (let [table-id    (table-id write)
                    database-id (table-id->database-id table-id)
                    _           (check-same-database (:database query) database-id)
                    _           (check-saved-question-sandboxing database-id)
                    inferred    (queries/infer-metadata-with-model-overrides query {:type :question})
                    columns     (or inferred
                                    (stored-columns query (keep id->card (candidate-ids write)) (original->copy query)))]
                (when columns
                  (check-columns-match-table-cols (table-cols database-id table-id) columns))
                (cond-> checked
                  columns (assoc-in [(if inferred :index->inferred :index->stored) i] columns))))
            {:index->inferred {}, :index->stored {}}
            queried)))

(defn- checked-writes
  "Runs the checks of [[save-sandboxes!]] that come before its first statement on `writes`, which give no `card_id`,
  and returns what the save needs of them: `:writes` with their queries inlined, `:id->stored`, the stored Sandboxes
  of those with an `:id`, `:index->reached`, the sandbox questions the query of each reads, by the index of the write,
  and what [[check-top-question-columns]] returns.

  With `lock?`, which needs a transaction, the stored Sandboxes and the sandbox questions are locked before they are
  checked, so that no other save and no deletion of unused sandbox questions changes them until the transaction ends."
  [writes {:keys [lock?]}]
  (sandbox.questions/check-sandbox-questions-collection writes)
  (let [writes       (mapv sandbox.questions/inline-write-query writes)
        existing-ids (into [] (comp (keep :id) (distinct)) writes)
        _            (when lock?
                       (sandbox.db/lock-sandboxes! existing-ids)
                       (sandbox.db/lock-cards! (sandbox.questions/reached-question-ids writes)))
        id->stored   (if (seq existing-ids) (sandbox.db/sandboxes-by-ids existing-ids) {})
        reached      (sandbox.questions/check-question-references writes id->stored)
        columns      (check-top-question-columns writes id->stored)]
    (sandbox.questions/check-remapping-columns writes id->stored)
    (merge {:writes writes, :id->stored id->stored, :index->reached reached} columns)))

(mu/defn check-sandbox-write :- :nil
  "Throws what [[save-sandboxes!]] throws for `write` before it writes, a 400 with the same `:reason` and message,
  and writes nothing. A refusal that only the statements of the save give, such as a Card of another worktree, is not
  made here."
  [write :- ::sandbox.schema/sandbox.write]
  (sandbox.questions/check-no-card-ids [write])
  (lib-be/with-metadata-provider-cache
    (checked-writes [write] nil))
  nil)

(defn native-query-columns
  "Runs the native queries that `writes` give and whose columns no stored Card has, for the columns that
  [[save-sandboxes!]] saves with them, and returns by the index of the write what
  [[queries/maybe-async-result-metadata]] returns: `:metadata`, or `:metadata-future` for a query that takes
  longer than a save waits. Checks `writes` first as [[check-sandbox-write]] does, so that no refused query runs. Call
  this before the transaction of the save, so that the transaction does not wait for a warehouse."
  [writes]
  (sandbox.questions/check-no-card-ids writes)
  (if-not (some #(and (map? (:query %)) (lib/native-only-query? (:query (sandbox.questions/inline-write-query %)))) writes)
    {}
    (lib-be/with-metadata-provider-cache
      (let [{:keys [writes index->stored]} (checked-writes writes nil)]
        (into {}
              (keep-indexed (fn [i {:keys [query]}]
                              (when (and (map? query)
                                         (lib/native-only-query? query)
                                         (not (index->stored i)))
                                [i (queries/maybe-async-result-metadata {:query query})])))
              writes)))))

(mu/defn save-sandboxes! :- [:sequential ::sandbox.schema/sandbox]
  "Apply `writes`, sandbox writes, in one transaction, and return each Sandbox as stored, in order. A write with an
  `:id` updates that Sandbox, one without creates a Sandbox. A write with a `:query` saves it, snippets, segments and
  measures inlined, as the query of the top sandbox question of the Sandbox, which then owns every sandbox question the
  query reads at any depth and no other; a nil `:query` makes the Sandbox attribute-only and deletes its sandbox
  questions; a write without one leaves them as they are.

  Throws a 400 with a `:reason`, and changes nothing:

  - for a `card_id`
  - for a query where there is no Collection of sandbox questions, in a remote sync worktree
  - for a query that cannot be inlined
  - for a query that reads a question that does not exist, an ordinary question, a sandbox question of another
    Sandbox, the top sandbox question of its own Sandbox, or two copies of one original
  - for a query on another Database than that of the Table
  - for a query on a Database that does not support `:saved-question-sandboxing`
  - for a top sandbox question whose columns do not match the Table
  - for an attribute remapping to a column that the MBQL query of the top sandbox question does not return

  Contacts no warehouse. The top sandbox question of a native query that no stored Card has the columns of is saved
  with those of `:native-query-columns`, what [[native-query-columns]] returned for `writes`, and without columns when
  it has none for the write."
  [writes :- [:sequential ::sandbox.schema/sandbox.write]
   opts   :- [:map {:closed true}
              [:creator-id [:maybe ::lib.schema.id/user]]
              [:native-query-columns {:optional true} [:map-of :int :map]]]]
  (sandbox.questions/check-no-card-ids writes)
  (if (empty? writes)
    []
    ;; one metadata provider for each Database across the queries of the write; a REST request has one already
    (lib-be/with-metadata-provider-cache
      (t2/with-transaction [_conn]
        (let [index->native  (:native-query-columns opts)
              {:keys [writes id->stored index->reached index->inferred index->stored]} (checked-writes writes {:lock? true})
              index->top     (save-top-questions! writes
                                                  id->stored
                                                  index->inferred
                                                  (merge (into {} (keep (fn [[i {:keys [metadata]}]] (when metadata [i metadata])))
                                                               index->native)
                                                         index->stored)
                                                  (:creator-id opts))
              _              (save-slow-columns! index->top index->native)
              _              (update-sandboxes! (into [] (keep-indexed (fn [i write]
                                                                         (when (:id write)
                                                                           (sandbox-update write (index->top i)))))
                                                      writes))
              created        (create-sandboxes! (into [] (keep-indexed (fn [i write]
                                                                         (when-not (:id write)
                                                                           (cond-> (select-keys write [:group_id :table_id :attribute_remappings])
                                                                             (index->top i) (assoc :card_id (index->top i))))))
                                                      writes))
              sandbox-ids    (in-input-order (map #(select-keys % [:id]) writes) #(hash-map :id %) created)]
          (own-sandbox-questions! (into {}
                                        (keep-indexed (fn [i write]
                                                        (when (contains? write :query)
                                                          [(:id (nth sandbox-ids i))
                                                           (cond-> (set (index->reached i))
                                                             (index->top i) (conj (index->top i)))])))
                                        writes))
          (let [id->sandbox (sandbox.db/sandboxes-by-ids (mapv :id sandbox-ids))]
            (mapv (comp id->sandbox :id) sandbox-ids)))))))

(defenterprise upsert-sandboxes-for-graph!
  "Create new `sandboxes` or update existing ones, returning each as stored with its sandbox questions, in order. If a
  sandbox has an `:id` it will be updated, otherwise it will be created. New sandboxes must have a `:table_id`
  corresponding to a sandboxed query path in the `permissions` table; if this does not exist, the sandbox will not be
  created. `native-columns` is what [[native-query-columns-for-graph]] returned for `sandboxes`."
  :feature :sandboxes
  [sandboxes native-columns]
  (sandbox.questions/assoc-questions (save-sandboxes! (mapv #(dissoc % :permission_id) sandboxes)
                                                      {:creator-id           api/*current-user-id*
                                                       :native-query-columns (or native-columns {})})))

(defenterprise native-query-columns-for-graph
  "The columns of the native queries of `sandboxes`, to pass to [[upsert-sandboxes-for-graph!]]. Runs those queries, so
  call it before the transaction of the save."
  :feature :sandboxes
  [sandboxes]
  (native-query-columns (mapv #(dissoc % :permission_id) sandboxes)))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/Sandbox [_model]
  {:skip?    false
   :sequence "group_table_access_policy_id_seq"})

(defmethod dependencies/spec :model/Sandbox [_model]
  {:type  :sandbox
   :items sandbox.db/dependency-sandbox-items

   :dependencies sandbox.dependencies/dependencies

   :dependency-columns #{:card_id}})
