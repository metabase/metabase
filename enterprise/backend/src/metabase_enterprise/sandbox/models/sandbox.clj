(ns metabase-enterprise.sandbox.models.sandbox
  "Model definition for sandboxes, aka Group Table Access Policies (old name). A sandbox is used to control access to a
  certain Table for a certain PermissionsGroup. Whenever a member of that group attempts to query the Table in question,
  a Saved Question specified by the GTAP is instead used as the source of the query.

  See documentation in [[metabase.permissions.models.permissions]] for more information about the Metabase permissions
  system."
  (:require
   [buddy.core.codecs :as codecs]
   [buddy.core.hash :as buddy-hash]
   [clojure.set :as set]
   [java-time.api :as t]
   [malli.util :as mut]
   [medley.core :as m]
   [metabase-enterprise.sandbox.closed-query :as closed-query]
   [metabase-enterprise.sandbox.db :as sandbox.db]
   [metabase-enterprise.sandbox.dependencies :as sandbox.dependencies]
   [metabase-enterprise.sandbox.schema :as sandbox.schema]
   [metabase.api.common :as api]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.audit-app.core :as audit]
   [metabase.dependencies.core :as dependencies]
   [metabase.events.core :as events]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.schema.util :as lib.schema.util]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.queries.schema :as queries.schema]
   [metabase.query-processor :as qp]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.query-processor.schema :as qp.schema]
   [metabase.request.core :as request]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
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
   :dataset_query        lib-be/transform-query-keeping-native-columns
   :result_metadata      mi/transform-result-metadata
   :conversion_state     mi/transform-keyword})

(defn reads-card?
  "Whether `sandbox` reads its policy through its card at query time, rather than storing its own."
  [sandbox]
  (nil? (:conversion_state sandbox)))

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
                          {:type          qp.error-type/bad-configuration
                           :status-code   400
                           :message       msg
                           :new-col       col
                           :expected      table-col-base-type
                           :actual        (:base_type col)
                           :response/keys #{:expected :actual}})))))))

(mu/defn- check-columns-match-table-of-database
  "Throws a 400 when a column of `result-metadata-columns` has a base type that does not derive from that of the
  same-named column of the Table with `table-id` of the Database with `database-id`, ignoring columns the Table lacks."
  [database-id             :- [:maybe ::lib.schema.id/database]
   table-id                :- ::lib.schema.id/table
   result-metadata-columns :- [:maybe ::queries.schema/card.result-metadata]]
  (let [table-cols (table-field-names->cols database-id table-id)]
    (doseq [col   result-metadata-columns
            :let  [table-col (get table-cols (:name col))]
            :when table-col]
      (check-column-types-match col table-col))))

(defn- columns-check-inputs
  "The result metadata of the Cards and the Database ids of the Tables of those of the sandbox `rows` that have a Card,
  as `[card-id->result-metadata table-id->database-id]`, each read once."
  [rows]
  (if-let [rows (not-empty (filterv (every-pred :card_id reads-card?) rows))]
    [(sandbox.db/cards-result-metadata (mapv :card_id rows))
     (sandbox.db/table-database-ids (mapv :table_id rows))]
    [{} {}]))

(defn- check-sandbox-columns
  "Throws a 400 when the Card of the sandbox `row` returns columns whose types differ from those of its Table, given the
  inputs [[columns-check-inputs]] read. A sandbox that stores its own query is not checked against its Card."
  [[card-id->result-metadata table-id->database-id] {card-id :card_id, table-id :table_id, :as row}]
  (when (and card-id (reads-card? row))
    (when-let [result-metadata (not-empty (card-id->result-metadata card-id))]
      (check-columns-match-table-of-database (table-id->database-id table-id) table-id result-metadata))))

(mu/defn check-columns-match-table
  "Make sure the result metadata data columns for the Card associated with the `sandbox` match up with the columns in
  the Table that's getting sandboxed."
  [sandbox :- [:map
               [:card_id {:optional true} [:maybe ::lib.schema.id/card]]
               [:table_id ::lib.schema.id/table]]]
  (check-sandbox-columns (columns-check-inputs [sandbox]) sandbox))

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
        (check-columns-match-table-of-database (table-id->database-id table-id) table-id new-result-metadata)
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

(defn- check-sandbox-cards
  "Throws a 400 unless every Sandbox of `rows` satisfies these rules:

  - its Card is of the default worktree, since every worktree shares the Sandboxes"
  [rows]
  (when-let [card-ids (seq (keep :card_id rows))]
    (when-not (sandbox.db/default-worktree-cards-exist? card-ids)
      (throw (ex-info (tru "A sandbox can only use a Card of the default worktree.") {:status-code 400})))))

(defn- check-new-sandboxes
  "Throws a 400 unless every row of `rows` satisfies these rules, with the refusal of the first row that breaks one:

  - its Card is of the default worktree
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

(defn- content-hash [{query :dataset_query, remappings :attribute_remappings, state :conversion_state}]
  (when (= state :closed)
    (-> [(some-> (not-empty query) lib-be/query-hash codecs/bytes->hex)
         (lib.schema.util/sorted-maps (or (sandbox.schema/normalize-attribute-remappings remappings) {})
                                      lib.schema.common/unfussy-sorted-map)]
        json/encode
        buddy-hash/sha3-256
        codecs/bytes->hex)))

(mu/defn create-sandboxes! :- [:sequential ::sandbox.schema/sandbox]
  "Insert the Sandbox `rows` in one transaction and return them in order, publishing their create event; a Card whose
  columns do not match the Table is a 400, and the group loses native query access to the Database of the Table where
  it has it. Each row gets its content hash."
  [rows :- [:sequential ::sandbox.schema/sandbox.create]]
  (mdb/create-batched! :model/Sandbox rows
                       {:before-create (fn [rows]
                                         (check-new-sandboxes rows)
                                         (mapv #(assoc % :content_hash (content-hash %))
                                               (remove-native-access-of-groups! rows)))
                        :after-create  #(events/publish-event! :event/sandbox-create (events/create-event %))}))

(defn- check-sandbox-updates
  "Throws a 400 unless every row of `updates` whose Sandbox `id->stored` holds satisfies these rules, with the refusal
  of the first row that breaks one, in this order for each:

  - a new Card is of the default worktree
  - a new Card's columns match the Table of the Sandbox
  - the Sandbox keeps its Table and its group"
  [updates id->stored]
  (check-sandbox-cards updates)
  (let [card-changed? (fn [{id :id :as row}]
                        (when-let [before (id->stored id)]
                          (and (contains? row :card_id)
                               (not= (:card_id row) (:card_id before))
                               (reads-card? (merge before row)))))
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

(defn- prepare-sandbox-updates
  "The `updates` of the Sandboxes `id->stored`, after [[check-sandbox-updates]], each with the content hash it gives its
  Sandbox when that changes."
  [updates id->stored]
  (check-sandbox-updates updates id->stored)
  (mapv (fn [{id :id :as row}]
          (if-let [before (id->stored id)]
            (let [hash (content-hash (merge before row))]
              (cond-> row
                (not= hash (:content_hash before)) (assoc :content_hash hash)))
            row))
        updates))

(mu/defn update-sandboxes! :- :nil
  "Apply `updates`, each the id of a Sandbox and the columns to set, in one transaction, publishing their update event;
  a new Card whose columns do not match the Table is a 400, the refusal of the first refused row being the one thrown.
  With `:unconverted-only?`, a Sandbox that no longer reads its card is left out."
  ([updates :- [:sequential ::sandbox.schema/sandbox.update]]
   (update-sandboxes! updates {}))
  ([updates                      :- [:sequential ::sandbox.schema/sandbox.update]
    {:keys [unconverted-only?]} :- [:map {:closed true} [:unconverted-only? {:optional true} :boolean]]]
   (mdb/update-batched! :model/Sandbox updates
                        {:before-update (fn [updates id->stored]
                                          (prepare-sandbox-updates
                                           (cond->> updates
                                             unconverted-only? (filterv #(some-> (id->stored (:id %)) reads-card?)))
                                           id->stored))
                         :reread?       true
                         :after-update  (fn [updates id->stored id->updated]
                                          (events/publish-event! :event/sandbox-update
                                                                 (events/update-event id->stored updates {:objects id->updated})))})))

(mu/defn delete-sandboxes! :- :nil
  "Delete the Sandboxes with `sandbox-ids` in one transaction, publishing their delete event."
  [sandbox-ids :- [:sequential ::lib.schema.id/sandbox]]
  (mdb/delete-batched! :model/Sandbox sandbox-ids
                       {:before-delete #(events/publish-event! :event/sandbox-delete (events/delete-event %))}))

(defn source-question-id
  "The id of the question `sandbox`'s query was copied from, or nil."
  [sandbox]
  (when-not (reads-card? sandbox)
    (:card_id sandbox)))

(defn attribute-only?
  "Whether `sandbox` has no query or card, and so restricts no columns."
  [sandbox]
  (if (reads-card? sandbox)
    (nil? (:card_id sandbox))
    (and (= :closed (:conversion_state sandbox))
         (nil? (:dataset_query sandbox)))))

(defn fingerprint-basis
  "`[id version native?]` for the sandbox fingerprint: the id and content hash of a sandbox with its own query, or
  the id and `:updated_at` of the `:card` hydrated on a sandbox read through its card. Nil without a content hash."
  [sandbox]
  (if (reads-card? sandbox)
    [(:card_id sandbox) (-> sandbox :card :updated_at) (= :native (get-in sandbox [:card :query_type]))]
    (when-let [content-hash (:content_hash sandbox)]
      [(:id sandbox) content-hash (lib/native-only-query? (:dataset_query sandbox))])))

(defn- bad-request [msg]
  (ex-info msg {:status-code 400, :message msg}))

(defn- native-columns
  "The columns of the native `query`, or nil when it does not run without the values of its attribute remappings."
  [query]
  (try
    (request/as-admin
      (-> (qp/process-query (assoc query :constraints {:max-results 1, :max-results-bare-rows 1}))
          :data :results_metadata :columns not-empty))
    (catch Exception e
      (log/infof "Cannot find the columns of a native sandbox query when saving it: %s" (ex-message e))
      nil)))

(defn- close-for-table [table-id query]
  (let [db-id (get (sandbox.db/table-database-ids [table-id]) table-id)]
    (when-not (= db-id (:database query))
      (throw (bad-request (tru "A sandbox query must use the same database as the table it sandboxes."))))
    (let [mp                              (lib-be/application-database-metadata-provider db-id)
          {closed :query, cols :columns} (closed-query/close (lib-be/normalize-query mp query {:strict? true}))
          cols                            (or cols (when (lib/native-only-query? closed)
                                                     (native-columns closed)))]
      (when (seq cols)
        (check-columns-match-table-of-database db-id table-id cols))
      {:dataset_query    closed
       :result_metadata  cols
       :conversion_state :closed
       :query_updated_at (t/offset-date-time)})))

(defn- source-question-query
  "The query of the question with `card-id`, read as admin. Throws a 400 when there is no such question, or when it is
  not of the default worktree."
  [card-id]
  (let [query (or (some-> (request/as-admin (sandbox.db/cards-by-id #{card-id})) (get card-id) :dataset_query not-empty)
                  (throw (bad-request (tru "Cannot copy the query of question {0}: it does not exist." card-id))))]
    (check-sandbox-cards [{:card_id card-id}])
    query))

(defn- policy-form [write]
  (let [forms (filter #(contains? write %) [:dataset_query :source_question_id :card_id])]
    (when (next forms)
      (throw (bad-request (tru "A sandbox write can carry only one of dataset_query, source_question_id and card_id."))))
    (first forms)))

(defn- policy-changes
  "The columns `write` sets on `sandbox` for the policy form it carries. A `card_id` the sandbox already records as its
  source question is no change."
  [{table-id :table_id, :as sandbox} write]
  (case (policy-form write)
    :dataset_query      (if-let [query (:dataset_query write)]
                          (assoc (close-for-table table-id query) :card_id nil)
                          {:dataset_query    nil
                           :result_metadata  nil
                           :card_id          nil
                           :conversion_state :closed
                           :query_updated_at (t/offset-date-time)})
    :source_question_id (let [card-id (:source_question_id write)]
                          (assoc (close-for-table table-id (source-question-query card-id)) :card_id card-id))
    :card_id            (when (or (reads-card? sandbox) (not= (:card_id write) (:card_id sandbox)))
                          {:card_id          (:card_id write)
                           :dataset_query    nil
                           :result_metadata  nil
                           :conversion_state nil
                           :query_updated_at nil})
    nil                 nil))

(mr/def ::prepared-write
  [:map {:closed true}
   [:id      {:optional true} ::lib.schema.id/sandbox]
   [:changes (mut/dissoc ::sandbox.schema/sandbox.update :id)]])

(mu/defn check-sandbox-write
  "Run the checks of saving `write`, a sandbox for the Table with `table-id`, without saving it."
  [table-id :- ::lib.schema.id/table
   write    :- ::sandbox.schema/sandbox.write]
  (policy-changes {:table_id table-id} write)
  nil)

(defn- prepare-write
  "The prepared write of `write`, with `stored` the Sandbox it updates, or nil for a new one."
  [stored write]
  (if stored
    {:id      (:id stored)
     :changes (merge (select-keys write [:attribute_remappings])
                     (policy-changes stored write))}
    {:changes (merge (select-keys write [:table_id :group_id :attribute_remappings])
                     (policy-changes write write))}))

(mu/defn prepare-sandbox-write :- ::prepared-write
  "Close the query `write` carries and work out the changes to save. Saving is [[save-prepared-sandbox-write!]], so that
  closing, which may run a query, can happen outside a transaction."
  [write :- ::sandbox.schema/sandbox.write]
  (prepare-write (when-let [id (:id write)] (api/check-404 (sandbox.db/sandbox id))) write))

(mu/defn save-prepared-sandbox-write! :- ::sandbox.schema/sandbox
  "Save a write from [[prepare-sandbox-write]] through [[create-sandboxes!]] or [[update-sandboxes!]], returning the
  sandbox."
  [{:keys [id changes]} :- ::prepared-write]
  (if id
    (do
      (when (seq changes)
        (update-sandboxes! [(assoc changes :id id)]))
      (sandbox.db/sandbox id))
    (first (create-sandboxes! [changes]))))

(mu/defn for-api :- [:maybe :map]
  "`sandbox` as the API returns it."
  [sandbox :- [:maybe ::sandbox.schema/sandbox]]
  (when sandbox
    (assoc sandbox :source_question_id (source-question-id sandbox))))

(defenterprise prepare-sandbox-writes
  "Close the queries `sandboxes` of a permissions graph carry, ready for [[upsert-sandboxes-for-graph!]]. The stored
  Sandboxes they update are read together; a missing one is a 404."
  :feature :sandboxes
  [sandboxes]
  (let [ids        (into [] (keep :id) sandboxes)
        id->stored (if (seq ids) (sandbox.db/sandboxes-by-ids ids) {})]
    (mapv (fn [sandbox]
            (prepare-write (when-let [id (:id sandbox)] (api/check-404 (id->stored id)))
                           (dissoc sandbox :permission_id)))
          sandboxes)))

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

(defenterprise upsert-sandboxes-for-graph!
  "Save `prepared`, as [[prepare-sandbox-writes]] returns them, returning each sandbox as the API returns it, in order:
  one with an `:id` is updated, one without is created. New sandboxes must have a `:table_id` corresponding to a
  sandboxed query path in the `permissions` table; if this does not exist, the sandbox will not be created."
  :feature :sandboxes
  [prepared]
  (let [existing-ids (into [] (keep :id) prepared)]
    (update-sandboxes! (into [] (keep (fn [{:keys [id changes]}]
                                        (when (and id (seq changes))
                                          (assoc changes :id id))))
                             prepared))
    (let [created     (create-sandboxes! (into [] (comp (remove :id) (map :changes)) prepared))
          id->sandbox (if (seq existing-ids) (sandbox.db/sandboxes-by-ids existing-ids) {})]
      (mapv for-api (in-input-order prepared id->sandbox created)))))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/Sandbox [_model]
  {:skip?    false
   :sequence "group_table_access_policy_id_seq"})

(defmethod dependencies/spec :model/Sandbox [_model]
  {:type  :sandbox
   :items sandbox.db/dependency-sandbox-items

   :hydrate      sandbox.dependencies/hydrate
   :dependencies sandbox.dependencies/dependencies

   :dependency-columns #{:dataset_query}})
