(ns metabase.search.appdb.worktree-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.query :as mdb.query]
   [metabase.config.core :as config]
   [metabase.events.core :as events]
   [metabase.global-system.mutable-component :as mc]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.search.appdb.core]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.appdb.specialization.api :as specialization]
   [metabase.search.config :as search.config]
   [metabase.search.core :as search]
   [metabase.search.db :as search.db]
   [metabase.search.deadline :as search.deadline]
   [metabase.search.engine :as search.engine]
   [metabase.search.impl :as search.impl]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.lease :as search.lease]
   [metabase.search.spec :as search.spec]
   [metabase.search.test-util :as search.tu]
   [metabase.search.worktree :as search.worktree]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.json :as json]
   [metabase.util.queue :as queue]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouse-schema.models.table-user-settings :as table-user-settings]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent Executors)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- metadata-worktree-ids
  "The worktree of each SearchIndexMetadata row naming one of `tables`, read across every worktree."
  [tables]
  (mdb/with-all-worktrees-scope
    (into {}
          (map (juxt (comp keyword :index_name) :worktree_id))
          (t2/query {:select [:index_name :worktree_id]
                     :from   [:search_index_metadata]
                     :where  [:in :index_name (map name tables)]}))))

(deftest ^:synchronized worktree-indexes-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (let [main-table     (search.index/active-table)
          ;; Committed, unlike a row of `mt/with-temp`, because the index metadata that references it is written on
          ;; a connection of its own.
          worktree-id    (t2/insert-returning-pk! :model/RemoteSyncWorktree {:branch "search-index-test-branch"})
          worktree-table (try
                           (let [worktree-table (mdb/with-worktree-scope worktree-id
                                                  (search.index/reset-index!)
                                                  (search.index/active-table))]
                             (testing "each worktree's tracked state names its own index, before any sync"
                               (is (= {:main main-table, :worktree worktree-table}
                                      {:main     (search.index/active-table)
                                       :worktree (mdb/with-worktree-scope worktree-id (search.index/active-table))})))
                             (testing "a worktree builds and activates its own index, and main keeps its own"
                               (is (=? {:main-active     main-table
                                        :worktree-active (every-pred some? #(not= main-table %))
                                        :worktree-table  true
                                        :metadata        {main-table     mdb/default-worktree-id
                                                          worktree-table worktree-id}}
                                       {:main-active     (:active (#'search.index/sync-tracking-atoms!))
                                        :worktree-active worktree-table
                                        :worktree-table  (search.index/exists? worktree-table)
                                        :metadata        (metadata-worktree-ids [main-table worktree-table])})))
                             (testing "a thread working in every worktree tracks only main's index"
                               ;; A pending index that only the worktree has shows a leak whatever order the rows come
                               ;; back in, unlike the active index that both have.
                               (let [{:keys [engine version lang_code]} (mdb/with-default-worktree-scope
                                                                          (t2/select-one :model/SearchIndexMetadata
                                                                                         :index_name (name main-table)))]
                                 (mdb/with-worktree-scope worktree-id
                                   (t2/insert! :model/SearchIndexMetadata {:engine     engine
                                                                           :version    version
                                                                           :lang_code  lang_code
                                                                           :status     :pending
                                                                           :index_name "search_index__worktree_only_pending"})))
                               (is (= {:active main-table}
                                      (-> (mdb/with-all-worktrees-scope (#'search.index/sync-tracking-atoms!))
                                          (dissoc :next-sync-at)))))
                             worktree-table)
                           (finally
                             (t2/delete! :model/RemoteSyncWorktree :id worktree-id)))]
      (testing "deleting a worktree deletes its index metadata, and the sweep then drops its table"
        (search.index/delete-obsolete-tables!)
        (is (= {:metadata       {main-table mdb/default-worktree-id}
                :main-table     true
                :worktree-table false}
               {:metadata       (metadata-worktree-ids [main-table worktree-table])
                :main-table     (search.index/exists? main-table)
                :worktree-table (boolean (search.index/exists? worktree-table))}))))))

(deftest ^:synchronized late-initialization-runs-in-the-default-worktree-test
  (testing "a late initialization from a thread working in every worktree builds main's index, and the call still throws"
    (doseq [[description call] {"outside a transaction" (fn [thunk] (thunk))
                                "inside a transaction"  (fn [thunk] (t2/with-transaction [_conn] (thunk)))}]
      (testing description
        (let [init (promise)]
          ;; A version of its own, so the lease that the other case may still be releasing does not refuse this one.
          (binding [search.spec/*testing-only-index-version-hash* (str (random-uuid))]
            (with-redefs [config/is-prod?                  true
                          search.index/sync-tracking-atoms! (constantly {})
                          search.engine/init!              (fn [_engine _opts]
                                                             (deliver init {:scope   (mdb/worktree-scope)
                                                                            :leased? (search.lease/leased?)}))]
              (is (=? {:search/index-not-found? true}
                      (mc/with-bindings {@#'search.index/late-initializations {}
                                         ;; the other case's run may still be exiting
                                         @#'search.deadline/active-runs #{}}
                        (mdb/with-all-worktrees-scope
                          (call #(try
                                   (#'search.index/index-not-found! nil nil)
                                   (catch clojure.lang.ExceptionInfo e
                                     (ex-data e))))))))
              (is (= {:scope mdb/default-worktree-scope, :leased? true}
                     (deref init 10000 ::timed-out))))))))))

(deftest ^:synchronized worktree-index-not-found-reports-whether-a-build-started-test
  (when config/ee-available?
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "index-not-found-test-branch"}]
      (with-redefs [config/is-prod? true]
        (mdb/with-worktree-scope worktree-id
          (doseq [[description started?] {"started" true, "refused, as while one runs" false}]
            (mt/with-dynamic-fn-redefs [search.worktree/request-index-build! (constantly (when started? (future nil)))]
              (testing (str "a worktree's missing index reports whether a build started, when it was " description)
                (is (=? {:forced-init? started?}
                        (try
                          (#'search.index/index-not-found! nil nil)
                          (catch clojure.lang.ExceptionInfo e
                            (ex-data e)))))))))))))

(deftest ^:synchronized index-metadata-writes-stay-in-their-worktree-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (let [{:keys [engine version lang_code]} (mdb/with-default-worktree-scope
                                               (t2/select-one :model/SearchIndexMetadata
                                                              :index_name (name (search.index/active-table))))
          worktree-id      (t2/insert-returning-pk! :model/RemoteSyncWorktree {:branch "search-index-scope-test-branch"})
          worktree-pending :search_index__worktree_scope_pending]
      (try
        (mdb/with-worktree-scope worktree-id
          (t2/insert! :model/SearchIndexMetadata {:engine     engine
                                                  :version    version
                                                  :lang_code  lang_code
                                                  :status     :pending
                                                  :index_name (name worktree-pending)}))
        (testing "a thread working in every worktree creates main's own pending index, whatever another worktree has"
          (mc/with-bindings {(search.index/indexes-handle) {}}
            (let [pending (mdb/with-all-worktrees-scope (search.index/maybe-create-pending!))]
              (try
                (is (= {pending mdb/default-worktree-id, worktree-pending worktree-id}
                       (metadata-worktree-ids [pending worktree-pending])))
                (finally
                  (mdb/with-default-worktree-scope
                    (t2/delete! :model/SearchIndexMetadata :index_name (name pending)))
                  (search.db/drop-search-index-table-if-exists! pending))))))
        (testing "the cleanup of expired pending indexes reaches every worktree"
          (mdb/with-worktree-scope worktree-id
            (t2/update! :model/SearchIndexMetadata {:index_name (name worktree-pending)}
                        {:created_at (t/minus (t/offset-date-time) (t/days 3))}))
          (mdb/with-default-worktree-scope
            (search.db/delete-expired-pending-index-metadata!
             nil
             {:engine :appdb, :version version, :lang-code lang_code}
             (t/minus (t/offset-date-time) (t/days 2))))
          (is (= {} (metadata-worktree-ids [worktree-pending]))))
        (finally
          (t2/delete! :model/RemoteSyncWorktree :id worktree-id))))))

(defn- indexed-ids
  "The ids of the `search-model` documents in the index `table`."
  [table search-model]
  (t2/select-fn-set :model_id table :model search-model))

(defn- in-index?
  "Whether the index `table` holds the `search-model` document with `id`."
  [table search-model id]
  (contains? (indexed-ids table search-model) (str id)))

(defn- display-data
  "The `display_data` of the `search-model` document with `id` in the index `table`, or nil."
  [table search-model id]
  (some-> (t2/select-one-fn :display_data table :model search-model :model_id (str id)) json/decode+kw))

(defn- legacy-input
  "The `legacy_input` of the `search-model` document with `id` in the index `table`, or nil."
  [table search-model id]
  (some-> (t2/select-one-fn :legacy_input table :model search-model :model_id (str id)) json/decode+kw))

(defn- written!
  "Queue the search updates that the write of the `model` row with `id`, as it is now, makes in this thread's worktree,
  as the search event handler does. `mt/with-temp` and `t2/update!` publish no lifecycle events."
  [model id]
  (search/bulk-update! [(t2/select-one model :id id)]))

(defn- insert!
  "Insert, committed, a row of `model`, which the writes below need since a transaction that never commits queues none
  of their search work, and return its id. A worktree's delete removes the rows made in its scope."
  [model row]
  (t2/insert-returning-pk! model (merge (mt/with-temp-defaults model) row)))

(defn- do-with-worktree-index!
  "Call `f` with the id of a new worktree, inside its scope, after building its index, with the `:remote-sync` feature
  that worktrees need. Deletes the worktree afterwards, and sweeps its index."
  [f]
  (let [worktree-id (t2/insert-returning-pk! :model/RemoteSyncWorktree {:branch (str "search-test-" (random-uuid))})]
    (try
      (mt/with-premium-features #{:remote-sync}
        (mdb/with-worktree-scope worktree-id
          (search/build-worktree-index!)
          (f worktree-id)))
      (finally
        (t2/delete! :model/RemoteSyncWorktree :id worktree-id)
        (search.index/delete-obsolete-tables!)))))

(defn- ids [xs] (set (map str xs)))

(defn- sql-error
  "An app DB error with SQLSTATE `state`."
  [state]
  (java.sql.SQLException. "Simulated app DB error" state))

(deftest ^:synchronized failed-worktree-batch-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (do-with-worktree-index!
       (fn [_]
         (let [active (search.index/active-table)]
           (mt/with-temp [:model/Card _ {:name "Failed worktree batch"}]
             (mt/with-dynamic-fn-redefs [search.index/batch-update! (fn [& _] (throw (sql-error "08006")))]
               (is (thrown? Exception (search/build-worktree-index!))))
             (is (= active (search.index/active-table)))
             (search/build-worktree-index!)
             (is (not= active (search.index/active-table))))))))))

(deftest ^:synchronized worktree-index-documents-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    ;; outside the transaction of `mt/with-temp`, which would roll main's index metadata back
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (mt/with-temp [:model/Card              {main-card :id}      {:name "Worktree index main card"}
                     :model/Table             {plain-table :id}    {:db_id (mt/id) :name "worktree_index_plain"}
                     :model/Table             {main-set-table :id} {:db_id (mt/id) :name "worktree_index_main_set"}
                     :model/Table             {wt-set-table :id}   {:db_id (mt/id) :name "worktree_index_wt_set"}
                     :model/TableUserSettings _                    {:table_id main-set-table :is_published true}]
        (written! :model/Card main-card)
        (do-with-worktree-index!
         (fn [_worktree-id]
           (mt/with-temp [:model/TableUserSettings {settings-id :id} {:table_id     wt-set-table
                                                                      :display_name "Worktree display name"}
                          :model/Card              {wt-card :id}     {:name "Worktree index worktree card"}]
             (written! :model/TableUserSettings settings-id)
             (written! :model/Card wt-card)
             ;; writes in a worktree that reach shared rows, which its index leaves to main's
             (written! :model/Table plain-table)
             (written! :model/Database (mt/id))
             (let [wt-index   (search.index/active-table)
                   main-index (mdb/with-default-worktree-scope (search.index/active-table))]
               (testing "a worktree's index holds its own content and the tables whose documents differ from main's"
                 (is (= {:cards    (ids [wt-card])
                         :tables   (ids [main-set-table wt-set-table])
                         :database #{}}
                        {:cards    (indexed-ids wt-index "card")
                         :tables   (into #{} (filter (ids [plain-table main-set-table wt-set-table]))
                                         (indexed-ids wt-index "table"))
                         :database (set (indexed-ids wt-index "database"))})))
               (testing "the worktree's documents of tables read the worktree's settings, not main's"
                 (is (=? {:main-set-published false
                          :wt-set-display     {:display_name "Worktree display name"}}
                         {:main-set-published (t2/select-one-fn :is_published wt-index
                                                                :model "table" :model_id (str main-set-table))
                          :wt-set-display     (display-data wt-index "table" wt-set-table)})))
               (testing "main's index keeps main's content only"
                 (is (= {:main-card true, :wt-card false}
                        {:main-card (contains? (indexed-ids main-index "card") (str main-card))
                         :wt-card   (contains? (indexed-ids main-index "card") (str wt-card))})))))))))))

(deftest ^:synchronized main-table-changes-reach-worktrees-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      ;; Committed, since `mt/with-temp` holds a transaction that never commits, so a delete queues none of its work
      (let [[plain-table set-table described-table :as table-ids]
            (for [table-name ["worktree_fanout_plain" "worktree_fanout_set" "worktree_fanout_described"]]
              (insert! :model/Table {:db_id (mt/id) :name table-name}))]
        (try
          (do-with-worktree-index!
           (fn [_worktree-id]
             (let [wt-index  (search.index/active-table)
                   wt-tables #(into #{} (filter (ids table-ids)) (indexed-ids wt-index "table"))]
               (mdb/with-default-worktree-scope
                 (table-user-settings/upsert-table-user-settings! (t2/select-one :model/Table :id set-table)
                                                                  {:is_published true})
                 (table-user-settings/upsert-table-user-settings! (t2/select-one :model/Table :id described-table)
                                                                  {:description "set"})
                 (table/update-tables! [{:id plain-table :description "plain"}])
                 (testing "main's settings give each worktree its own document of a table, and nothing else"
                   (is (= (ids [set-table described-table]) (wt-tables))))
                 (table-user-settings/delete-table-user-settings!
                  (table-user-settings/ids-of-tables [described-table]))
                 (testing "main dropping a table's settings row removes the worktree's own document of it"
                   (is (= (ids [set-table]) (wt-tables))))
                 (table/update-tables! [{:id set-table :description "described in main"}])
                 (testing "main's change to a table a worktree holds reaches the worktree's document"
                   (is (=? {:description "described in main"}
                           (display-data wt-index "table" set-table))))
                 (testing "main deleting a table removes the worktree's document of it"
                   (table/delete-tables! [set-table described-table])
                   (is (= #{} (wt-tables))))))))
          (finally
            (table/delete-tables! table-ids)))))))

(deftest ^:synchronized main-hiding-a-table-reaches-worktrees-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (mt/with-temp [:model/Table {shown-table :id}     {:db_id (mt/id) :name "worktree_shown_hidden_in_main"}
                     :model/Table {inherits-table :id}  {:db_id (mt/id) :name "worktree_inherits_hidden_in_main"}]
        (do-with-worktree-index!
         (fn [_worktree-id]
           (mt/with-temp [:model/TableUserSettings {shown-id :id}    {:table_id       shown-table
                                                                      :data_layer     :internal
                                                                      :data_layer_set true}
                          :model/TableUserSettings {inherits-id :id} {:table_id     inherits-table
                                                                      :display_name "Inherits main's data layer"}]
             (written! :model/TableUserSettings shown-id)
             (written! :model/TableUserSettings inherits-id)
             (let [wt-index (search.index/active-table)]
               (testing "the worktree holds both tables before main hides them"
                 (is (= [true true] [(in-index? wt-index "table" shown-table) (in-index? wt-index "table" inherits-table)])))
               (mdb/with-default-worktree-scope
                 (table/update-tables! (for [id [shown-table inherits-table]]
                                         {:id id, :data_layer :hidden, :description "hidden in main"}))
                 (testing "main's index drops both tables"
                   (is (= [false false] [(in-index? (search.index/active-table) "table" shown-table)
                                         (in-index? (search.index/active-table) "table" inherits-table)])))
                 (testing "a worktree whose own settings still show the table re-derives its document"
                   (is (=? {:description "hidden in main"} (display-data wt-index "table" shown-table))))
                 (testing "a worktree that takes main's data layer drops its document"
                   (is (false? (in-index? wt-index "table" inherits-table)))))))))))))

(deftest ^:synchronized worktree-settings-edits-reach-its-index-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (mt/with-temp [:model/Table {table-id :id :as table} {:db_id       (mt/id)
                                                            :name        "worktree_settings_edit"
                                                            :description "Described in main"}]
        (do-with-worktree-index!
         (fn [_worktree-id]
           (let [wt-index (search.index/active-table)]
             ;; The real write function, which publishes the events, unlike `mt/with-temp`; in a worktree it writes only
             ;; the settings row, which the worktree's view of the Table reads.
             (table-user-settings/upsert-table-user-settings! table {:display_name "First worktree name"})
             (testing "creating the worktree's settings row gives its index its own document of the table"
               (is (=? {:display_name "First worktree name", :description "Described in main"}
                       (display-data wt-index "table" table-id))))
             (table-user-settings/upsert-table-user-settings! table {:display_name "Second worktree name"})
             (testing "editing the worktree's existing settings row re-derives its document"
               (is (=? {:display_name "Second worktree name"} (display-data wt-index "table" table-id))))
             (table-user-settings/upsert-table-user-settings! table {:description nil})
             (testing "setting only a flag, here that the worktree's description is unset, re-derives its document"
               (is (=? {:description nil} (display-data wt-index "table" table-id))))
             (table-user-settings/upsert-table-user-settings! table {:data_layer :hidden})
             (testing "hiding the table in the worktree's existing settings row drops its document"
               (is (false? (in-index? wt-index "table" table-id)))))))))))

;; Main's index then serves the table, so a document left in the worktree's index would show it twice.
(deftest ^:synchronized build-drops-a-table-that-stops-being-the-worktrees-own-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (doseq [stale-write? [false true]]
      (testing (if stale-write?
                 "when another node then writes the document it read before the settings row went"
                 "when nothing else writes the document")
        (search.tu/with-sync-search-indexing
          (mt/with-temp [:model/Table {lost-table :id} {:db_id (mt/id) :name "worktree_lost_during_build"}
                         :model/Table {kept-table :id} {:db_id (mt/id) :name "worktree_kept_during_build"}]
            (do-with-worktree-index!
             (fn [_worktree-id]
               (mt/with-temp [:model/TableUserSettings {settings-id :id} {:table_id lost-table :display_name "Lost"}
                              :model/TableUserSettings _                 {:table_id kept-table :display_name "Kept"}]
                 (let [upsert!     specialization/batch-upsert-unless-newer!
                       lost-entry? (fn [{:keys [model model_id]}]
                                     (= ["table" (str lost-table)] [model (str model_id)]))
                       lost?       (atom false)]
                   (with-redefs [specialization/batch-upsert-unless-newer!
                                 (fn [conn table entries since]
                                   ;; The build has read the table, and has not written its row yet.
                                   (when (and (some lost-entry? entries) (compare-and-set! lost? false true))
                                     (t2/delete! :model/TableUserSettings :id settings-id)
                                     (written! :model/Table lost-table)
                                     (when stale-write?
                                       (t2/with-connection [other-conn (mdb/app-db)]
                                         ;; An incremental write has a time of its own, not the build's.
                                         (specialization/batch-upsert! other-conn table
                                                                       (for [entry (filter lost-entry? entries)]
                                                                         (assoc entry :updated_at [:clock-timestamp]))))))
                                   (upsert! conn table entries since))]
                     (search/build-worktree-index!))
                   (is (true? @lost?) "the settings row was removed during the build")
                   (is (= {:lost false, :kept true}
                          {:lost (in-index? (search.index/active-table) "table" lost-table)
                           :kept (in-index? (search.index/active-table) "table" kept-table)}))))))))))))

;; Main's documents of the worktree's own tables are left out of its searches, so the table would show nowhere.
(deftest ^:synchronized reconcile-keeps-a-table-that-becomes-the-worktrees-own-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (mt/with-temp [:model/Table {restored-table :id} {:db_id (mt/id) :name "worktree_restored_during_reconcile"}
                     :model/Table {other-table :id}    {:db_id (mt/id) :name "worktree_never_own"}]
        (do-with-worktree-index!
         (fn [_worktree-id]
           (let [existing-doc-ids (mt/original-fn #'search.ingestion/existing-doc-ids)
                 restored?        (atom false)
                 indexed          (fn []
                                    {:restored (in-index? (search.index/active-table) "table" restored-table)
                                     :other    (in-index? (search.index/active-table) "table" other-table)})]
             (mt/with-dynamic-fn-redefs [search.ingestion/existing-doc-ids
                                         (fn [search-model ids]
                                           (u/prog1 (existing-doc-ids search-model ids)
                                             ;; Another node adds a settings row, and indexes the table, once the
                                             ;; reconcile has found that the table is not the worktree's own.
                                             (when (compare-and-set! restored? false true)
                                               (is (= #{} <>))
                                               (t2/insert! :model/TableUserSettings
                                                           {:table_id restored-table :display_name "Restored"})
                                               (written! :model/Table restored-table)
                                               (is (= {:restored true, :other false} (indexed))))))]
               (search.ingestion/bulk-ingest! [(search.ingestion/reconcile "table" [restored-table other-table])]))
             (is (true? @restored?))
             (is (= {:restored true, :other false} (indexed))))))))))

(deftest ^:synchronized main-database-delete-reaches-worktrees-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (let [db-id    (insert! :model/Database {:name "Worktree tombstoned database"})
            table-id (insert! :model/Table {:db_id db-id :name "worktree_tombstoned_table"})]
        (try
          (do-with-worktree-index!
           (fn [_worktree-id]
             (let [settings-id (t2/insert-returning-pk! :model/TableUserSettings {:table_id     table-id
                                                                                  :display_name "Tombstoned"})
                   wt-index    (search.index/active-table)]
               (written! :model/TableUserSettings settings-id)
               (testing "the worktree holds its own document of the table"
                 (is (contains? (indexed-ids wt-index "table") (str table-id))))
               (mdb/with-default-worktree-scope
                 (database/delete-databases! [db-id]))
               (testing "main deleting the table's Database removes the worktree's document of it"
                 (is (not (contains? (indexed-ids wt-index "table") (str table-id))))))))
          (finally
            (when (t2/exists? :model/Database :id db-id)
              (database/delete-databases! [db-id]))))))))

(deftest ^:synchronized queued-writes-carry-their-worktree-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (do-with-worktree-index!
     (fn [worktree-id]
       (mt/with-temp [:model/Card {wt-card :id} {:name "Queued and tagged worktree card"}]
         (let [test-queue   (queue/delay-queue)
               after-commit (atom nil)
               message      ["card" [:= :this.id wt-card]]]
           (with-redefs [search.ingestion/queue           test-queue
                         search.ingestion/pending-updates (atom 0)
                         ;; `mt/with-temp` holds a transaction that never commits, so keep the callback to run later
                         mdb/do-after-commit              (fn [thunk] (reset! after-commit thunk))]
             ;; `sync? false` explicitly, or the write takes the sync branch
             (search.ingestion/ingest-maybe-async! [message] false)
             ;; an outer transaction can commit after the worktree's scope has ended
             (mdb/with-default-worktree-scope
               (@after-commit))
             (let [queued (mapv :value test-queue)]
               (testing "a queued write made in a worktree carries the worktree's id"
                 (is (= [worktree-id] (map #'search.ingestion/message-worktree-id queued))))
               (mdb/with-default-worktree-scope
                 (#'search.ingestion/ingest-batch! queued))
               (testing "the worker applies it to the worktree's index, not main's"
                 (is (= {:worktree true, :main false}
                        {:worktree (contains? (indexed-ids (search.index/active-table) "card") (str wt-card))
                         :main     (contains? (indexed-ids (mdb/with-default-worktree-scope (search.index/active-table))
                                                           "card")
                                              (str wt-card))})))))))))))

(deftest ^:synchronized queued-deletes-carry-their-worktree-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (do-with-worktree-index!
     (fn [worktree-id]
       (let [test-queue    (queue/delay-queue)
             after-commits (atom clojure.lang.PersistentQueue/EMPTY)]
         (with-redefs [search.ingestion/queue                  test-queue
                       search.ingestion/pending-updates        (atom 0)
                       search.ingestion/index-worker-exists?   (constantly true)
                       ;; keep each callback, including those a callback registers, to run once the scope has ended
                       mdb/do-after-commit                     (fn [thunk] (swap! after-commits conj thunk))]
           ;; a delete hands its search work off this way, see `metabase.search.events`
           (search/after-commit! "delete" (fn [] (search/delete! :model/Card [Integer/MAX_VALUE])))
           ;; an outer transaction can commit after the worktree's scope has ended
           (mdb/with-default-worktree-scope
             (loop []
               (when-let [thunk (peek @after-commits)]
                 (swap! after-commits pop)
                 (thunk)
                 (recur))))
           (testing "a delete made in a worktree queues its tombstones with the worktree's id"
             (is (= [worktree-id]
                    (distinct (map (comp #'search.ingestion/message-worktree-id :value) test-queue)))))))))))

(deftest ^:synchronized shared-row-writes-do-not-wait-for-the-index-lock-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (let [table-id   (insert! :model/Table {:db_id (mt/id) :name "worktree_lock_table"})
          created-id (atom nil)]
      (try
        (do-with-worktree-index!
         (fn [worktree-id]
           (doseq [[description write!]
                   [["creating" #(reset! created-id (:id (first (table/create-tables! [{:db_id  (mt/id)
                                                                                        :name   "worktree_lock_created"
                                                                                        :active true}]))))]
                    ["updating" #(table/update-tables! [{:id table-id :display_name "Renamed under the lock"}])]
                    ["deleting" #(table/delete-tables! [table-id])]]]
             (let [test-queue (queue/delay-queue)
                   held       (promise)
                   release    (promise)]
               (with-redefs [search.ingestion/queue                test-queue
                             search.ingestion/pending-updates      (atom 0)
                             search.ingestion/index-worker-exists? (constantly true)]
                 ;; a read of the worktree's stale state would sync it, which takes the lock
                 (mc/swap! (search.index/indexes-handle) assoc-in [worktree-id :next-sync-at] nil)
                 (let [holder (future
                                (mc/with-slot-lock (search.index/indexes-handle)
                                  (deliver held true)
                                  (deref release 60000 nil)))
                       _      (is (true? (deref held 10000 ::timed-out)))
                       writer (future
                                (mdb/with-default-worktree-scope
                                  (t2/with-transaction [_conn]
                                    (write!)))
                                ::committed)]
                   (try
                     (testing (str description " a Table commits while a reindex holds the lock on the tracked indexes")
                       (is (= ::committed (deref writer 10000 ::waited)))
                       (testing "and queues the worktree's update"
                         (is (contains? (into #{} (map (comp #'search.ingestion/message-worktree-id :value)) test-queue)
                                        worktree-id))))
                     (finally
                       (deliver release true)
                       @holder
                       ;; the redefs are global, so a write that did wait must finish inside them
                       (deref writer 10000 nil)))))))))
        (finally
          (table/delete-tables! (cond-> [table-id] @created-id (conj @created-id))))))))

(deftest ^:synchronized sync-write-in-every-worktree-updates-main-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (mt/with-temp [:model/Card {main-card :id} {:name "Main card written in every worktree"}]
      (do-with-worktree-index!
       (fn [_worktree-id]
         (mt/with-temp [:model/Card {wt-card :id} {:name "Worktree card written in every worktree"}]
           (mdb/with-all-worktrees-scope
             (search.ingestion/ingest-maybe-async! [["card" [:in :this.id [main-card wt-card]]]] true))
           (testing "a synchronous write made in every worktree at once updates main's index with main's rows only"
             (is (= (ids [main-card])
                    (into #{}
                          (filter (ids [main-card wt-card]))
                          (indexed-ids (mdb/with-default-worktree-scope (search.index/active-table)) "card")))))))))))

(deftest ^:synchronized worktree-writes-skip-engines-without-worktree-indexes-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (let [calls (atom [])
          track (fn [_engine _ _] (swap! calls conj (mdb/worktree-id)) {})]
      (.addMethod ^clojure.lang.MultiFn search.engine/update! ::no-worktree-index (fn [e docs] (track e docs nil)))
      (.addMethod ^clojure.lang.MultiFn search.engine/delete! ::no-worktree-index track)
      (try
        (mt/with-dynamic-fn-redefs [search.engine/active-engines (constantly [:search.engine/appdb ::no-worktree-index])]
          (search.tu/with-sync-search-indexing
            (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "worktree_engine_filter_table"}]
              (do-with-worktree-index!
               (fn [_worktree-id]
                 (mt/with-temp [:model/TableUserSettings {settings-id :id} {:table_id     table-id
                                                                            :display_name "Engine filter"}
                                :model/Card              {card-id :id}     {:name "Engine filter card"}]
                   (written! :model/TableUserSettings settings-id)
                   (written! :model/Card card-id)
                   (mdb/with-default-worktree-scope
                     (table/update-tables! [{:id table-id :description "fanned out"}]))
                   (testing "main's write is fanned out to the worktree"
                     (is (=? {:description "fanned out"}
                             (display-data (search.index/active-table) "table" table-id)))))))
              (testing "an engine without worktree indexes takes main's writes, but none made in a worktree or fanned out to one"
                (is (seq @calls))
                (is (every? #{mdb/default-worktree-id} @calls))))))
        (finally
          (remove-method search.engine/update! ::no-worktree-index)
          (remove-method search.engine/delete! ::no-worktree-index))))))

(deftest ^:synchronized own-tables-in-partitions-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (mt/with-temp [:model/Table {table-1 :id} {:db_id (mt/id) :name "worktree_partition_1"}
                     :model/Table {table-2 :id} {:db_id (mt/id) :name "worktree_partition_2"}]
        (let [statements          (atom [])
              spec-index-reducible @#'search.ingestion/spec-index-reducible
              fixture-ids         (fn [where-clause]
                                    (count (filter #{table-1 table-2} (tree-seq sequential? seq where-clause))))]
          ;; every read of the worktree's own Tables then spans several statements
          (with-redefs [mdb.query/select-partition-size          1
                        search.ingestion/spec-index-reducible (fn [search-model & [where-clause :as more]]
                                                                (when (and (= "table" search-model)
                                                                           (mdb/non-default-worktree?))
                                                                  (swap! statements conj where-clause))
                                                                (apply spec-index-reducible search-model more))]
            (do-with-worktree-index!
             (fn [_worktree-id]
               (mt/with-temp [:model/TableUserSettings {settings-1 :id} {:table_id table-1 :display_name "Partition 1"}
                              :model/TableUserSettings {settings-2 :id} {:table_id table-2 :display_name "Partition 2"}]
                 (written! :model/TableUserSettings settings-1)
                 (written! :model/TableUserSettings settings-2)
                 (let [table-ids #(into #{} (filter (ids [table-1 table-2])) (indexed-ids (search.index/active-table) "table"))]
                   (testing "a worktree's own writes reach its index"
                     (is (= (ids [table-1 table-2]) (table-ids))))
                   (testing "a worktree build holds every own Table across partitions"
                     (search/build-worktree-index!)
                     (is (= (ids [table-1 table-2]) (table-ids))))
                   (testing "no statement of the worktree's writes or build names more than one partition's worth of Tables"
                     (is (seq @statements))
                     (is (every? #(<= (fixture-ids %) 1) @statements)))
                   (testing "main's change to several own Tables reaches the worktree"
                     (mdb/with-default-worktree-scope
                       (table/update-tables! [{:id table-1 :description "partitioned"}
                                              {:id table-2 :description "partitioned"}]))
                     (is (=? {:description "partitioned"} (display-data (search.index/active-table) "table" table-1)))
                     (is (=? {:description "partitioned"} (display-data (search.index/active-table) "table" table-2)))
                     (is (= (ids [table-1 table-2]) (table-ids))))))))))))))

(deftest ^:synchronized queued-failures-of-every-worktree-are-logged-test
  (when config/ee-available?
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-1 :id} {:branch "queued-failure-test-branch-1"}
                   :model/RemoteSyncWorktree {worktree-2 :id} {:branch "queued-failure-test-branch-2"}]
      ;; The batch subtracts its messages from the count of pending updates, which never counted these.
      (with-redefs [search.ingestion/pending-updates (atom 2)
                    search.ingestion/bulk-ingest!    (fn [_messages]
                                                       (throw (ex-info (str "failed in " (mdb/worktree-id)) {})))]
        (mt/with-log-messages-for-level [messages [metabase.search.ingestion :error]]
          (testing "the first failure is rethrown"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo (re-pattern (str "failed in " worktree-1))
                                  (#'search.ingestion/ingest-batch!
                                   (for [worktree-id [worktree-1 worktree-2]]
                                     (mdb/with-worktree-scope worktree-id
                                       ((#'search.ingestion/worktree-tagger) ["card" [:= :this.id 1]])))))))
          (testing "every worktree's failure is logged with its id"
            (is (= #{worktree-1 worktree-2}
                   (into #{}
                         (keep #(some->> (:message %)
                                         (re-find #"Failed to apply queued search updates in worktree (\d+)")
                                         second
                                         parse-long))
                         (messages))))))))))

(deftest shared-documents-clause-binds-no-table-ids-test
  (testing "a worktree's owned Tables, however many, add no bind parameters to the search of main's index"
    (mt/with-dynamic-fn-redefs [search.db/own-table-ids (fn [_worktree-id] (set (range 1 70001)))]
      (mdb/with-worktree-scope Integer/MAX_VALUE
        (let [[_sql & params] (mdb/compile {:select [:model_id]
                                            :from   [:search_index]
                                            :where  (#'metabase.search.appdb.core/shared-documents-clause)})]
          (is (= ["database" "table"] params)))))))

(deftest shared-search-models-test
  (testing "the search models every worktree shares are those whose model is not scoped to a worktree"
    (is (= (into #{}
                 (remove #(isa? (:model (search.spec/search-model-spec %)) :hook/worktree-id))
                 search.spec/search-models)
           @#'search.ingestion/shared-search-models))))

(deftest ^:synchronized failed-worktree-leaves-other-worktrees-table-changes-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (mt/with-temp [:model/Table {set-table :id} {:db_id (mt/id) :name "worktree_fanout_failure"}]
        (do-with-worktree-index!
         (fn [worktree-a]
           (let [index-a (search.index/active-table)]
             (mdb/with-default-worktree-scope
               (do-with-worktree-index!
                (fn [worktree-b]
                  (let [index-of        {worktree-a index-a, worktree-b (search.index/active-table)}
                        table-ids       #(into #{} (filter (ids [set-table])) (indexed-ids (index-of %) "table"))
                        update!         (mt/original-fn #'search.ingestion/update!)
                        ;; the worktree applied first fails, so the one after it shows that the failure did not stop it
                        failed          (atom nil)
                        failing-update! (fn [documents removed]
                                          (when (mdb/non-default-worktree?)
                                            (compare-and-set! failed nil (mdb/worktree-id))
                                            (when (= @failed (mdb/worktree-id))
                                              (throw (ex-info "Index write failed" {}))))
                                          (update! documents removed))]
                    (mdb/with-default-worktree-scope
                      (mt/with-temp [:model/TableUserSettings _ {:table_id set-table :is_published true}]
                        (mt/with-prometheus-system! [_ system]
                          (mt/with-dynamic-fn-redefs [search.ingestion/update! failing-update!]
                            (let [result   (mt/with-log-messages-for-level [messages :error]
                                             {:thrown   (try
                                                          (table-user-settings/upsert-table-user-settings!
                                                           (t2/select-one :model/Table :id set-table)
                                                           {:display_name "Failing in one worktree"})
                                                          nil
                                                          (catch Exception e e))
                                              :messages (messages)})
                                  other-id (first (remove #{@failed} [worktree-a worktree-b]))]
                              (testing "a failure in one worktree is logged, and the other worktree still gets the change"
                                (is (= {:thrown   nil
                                        :messages #{(str "Failed to apply the changes to shared rows to the search index"
                                                         " of worktree " @failed)}
                                        :failed   #{}
                                        :other    (ids [set-table])}
                                       (assoc result
                                              :messages (into #{}
                                                              (comp (map :message) (filter #(str/starts-with? % "Failed to apply")))
                                                              (:messages result))
                                              :failed   (table-ids @failed)
                                              :other    (table-ids other-id)))))
                              (testing "the failure is counted"
                                (is (== 1 (mt/metric-value system :metabase-search/index-error))))))))))))))))))))

(deftest ^:synchronized failed-worktree-lookup-leaves-main-table-changes-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "worktree_fanout_lookup_failure"}]
        (do-with-worktree-index!
         (fn [_worktree-id]
           (mdb/with-default-worktree-scope
             (mt/with-prometheus-system! [_ system]
               (mt/with-dynamic-fn-redefs [search.db/indexed-worktree-ids
                                           (fn [& _] (throw (ex-info "Worktree read failed" {})))]
                 (let [{:keys [thrown messages]}
                       (mt/with-log-messages-for-level [messages [metabase.search.ingestion :error]]
                         {:thrown   (try
                                      (table/update-tables! [{:id table-id :description "changed in main"}])
                                      nil
                                      (catch Exception e e))
                          :messages (into #{} (map :message) (messages))})]
                   (testing "a failure finding the worktree indexes does not fail main's write"
                     (is (nil? thrown))
                     (is (contains? (indexed-ids (search.index/active-table) "table") (str table-id))))
                   (testing "the failure is logged and counted"
                     (is (contains? messages
                                    "Failed to find the worktree indexes for the changes to shared rows"))
                     (is (== 1 (mt/metric-value system :metabase-search/index-error))))))))))))))

(deftest ^:synchronized no-worktree-lookup-without-remote-sync-test
  (when (search.engine/supported-engine? :search.engine/appdb)
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "worktree_lookup_without_remote_sync"}]
        (mt/with-premium-features #{}
          (let [lookups (atom 0)]
            (mt/with-dynamic-fn-redefs [search.db/indexed-worktree-ids (fn [& _] (swap! lookups inc) #{})]
              (table/update-tables! [{:id table-id :description "changed without remote sync"}]))
            (testing "a write to a shared row looks up no worktree indexes on an instance that cannot have worktrees"
              (is (zero? @lookups)))))))))

(deftest ^:synchronized failed-worktree-lookup-leaves-the-transaction-usable-test
  (when (and (= :postgres (mdb/db-type))
             config/ee-available?
             (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "worktree_fanout_sql_failure"}]
        (do-with-worktree-index!
         (fn [_worktree-id]
           (mdb/with-default-worktree-scope
             (mt/with-dynamic-fn-redefs [search.db/indexed-worktree-ids
                                         (fn [& _] (t2/query {:select [:*] :from [:no_such_table_for_this_test]}))]
               (t2/with-transaction [_conn]
                 (table/update-tables! [{:id table-id :description "changed in main"}])
                 (testing "a failed statement finding the worktree indexes leaves the caller's transaction usable"
                   (is (= [{:ok 1}] (t2/query {:select [[[:inline 1] :ok]]})))))))))))))

(deftest ^:synchronized worktree-database-changes-reach-main-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (mt/with-temp [:model/Database {db-id :id}    {:name "Worktree rename before"}
                     :model/Table    {table-id :id} {:db_id db-id :name "worktree_rename_table"}]
        (written! :model/Database db-id)
        (written! :model/Table table-id)
        (let [main-index (search.index/active-table)]
          (do-with-worktree-index!
           (fn [_worktree-id]
             (database/update-databases! [{:id db-id :name "Worktree rename after"}])
             (testing "a Database renamed in a worktree, which every worktree shares, renames main's document of it"
               (is (= "Worktree rename after"
                      (mdb/with-default-worktree-scope
                        (t2/select-one-fn :name main-index :model "database" :model_id (str db-id))))))
             (testing "and refreshes main's documents of its Tables"
               (is (= "Worktree rename after"
                      (mdb/with-default-worktree-scope
                        (:database_name (legacy-input main-index "table" table-id))))))
             (testing "and the worktree's index still holds no Database documents"
               (is (empty? (indexed-ids (search.index/active-table) "database")))))))))))

(deftest ^:synchronized queued-updates-apply-in-their-worktree-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (mt/with-temp [:model/Card {main-card :id} {:name "Queued main card"}]
      (do-with-worktree-index!
       (fn [_worktree-id]
         (mt/with-temp [:model/Card {wt-card :id} {:name "Queued worktree card"}]
           (let [message    (fn [id] ["card" [:= :this.id id]])
                 wt-message ((#'search.ingestion/worktree-tagger) (message wt-card))
                 wt-index   (search.index/active-table)
                 main-index (mdb/with-default-worktree-scope (search.index/active-table))
                 cards      #(into #{} (filter (ids [main-card wt-card])) (indexed-ids % "card"))]
             ;; The batch subtracts its messages from the count of pending updates. These were never queued, so it
             ;; counts against a counter of its own, or the shared one would drop below zero and never read idle again.
             (with-redefs [search.ingestion/pending-updates (atom 2)]
               (mdb/with-default-worktree-scope
                 (#'search.ingestion/ingest-batch! [(message main-card) wt-message])))
             (is (= {:main (ids [main-card]), :worktree (ids [wt-card])}
                    {:main (cards main-index), :worktree (cards wt-index)})))))))))

(deftest ^:synchronized failed-assertion-leaves-other-worktrees-updates-test
  (when config/ee-available?
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "failed-assertion-test-branch"}]
      (let [applied (atom [])]
        ;; The batch subtracts its messages from the count of pending updates, which never counted these.
        (with-redefs [search.ingestion/pending-updates (atom 2)
                      search.ingestion/bulk-ingest!    (fn [_messages]
                                                         (if (mdb/non-default-worktree?)
                                                           (swap! applied conj (mdb/worktree-id))
                                                           (throw (AssertionError. "a failed :pre check"))))]
          (testing "a failed assertion in one worktree's updates is rethrown once the next worktree's have applied"
            (is (thrown? AssertionError
                         (#'search.ingestion/ingest-batch!
                          [["card" [:= :this.id 1]]
                           (mdb/with-worktree-scope worktree-id
                             ((#'search.ingestion/worktree-tagger) ["card" [:= :this.id 2]]))])))
            (is (= [worktree-id] @applied))))))))

(deftest ^:synchronized search-in-a-worktree-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (mt/with-temp [:model/Card  {main-card :id}    {:name "Zqwk main card"}
                     :model/Table {plain-table :id}  {:db_id (mt/id) :name "zqwk_plain"}
                     :model/Table {set-table :id}    {:db_id (mt/id) :name "zqwk_set"}
                     :model/Table {hidden-table :id} {:db_id (mt/id) :name "zqwk_hidden"}]
        (written! :model/Card main-card)
        (written! :model/Table plain-table)
        (written! :model/Table set-table)
        (written! :model/Table hidden-table)
        (do-with-worktree-index!
         (fn [_worktree-id]
           (mt/with-temp [:model/TableUserSettings {settings-id :id} {:table_id     set-table
                                                                      :display_name "Zqwk worktree display"}
                          :model/TableUserSettings {hidden-id :id}   {:table_id hidden-table :data_layer :hidden}
                          :model/Card              {wt-card :id}     {:name "Zqwk worktree card"}]
             (written! :model/TableUserSettings settings-id)
             (written! :model/TableUserSettings hidden-id)
             (written! :model/Card wt-card)
             (let [results (search.tu/search-results "zqwk" {:search-engine "appdb"})
                   hits    (frequencies (map (juxt :model :id) results))]
               (testing "a worktree with an index is searched through the appdb engine"
                 (is (= :search.engine/appdb (#'search.impl/parse-engine "appdb"))))
               (testing "a search finds the worktree's content and main's shared tables once each, not main's own content or hidden tables"
                 (is (=? {:hits       {["card" wt-card]       1
                                       ["table" plain-table]  1
                                       ["table" set-table]    1}
                          :main-card? false
                          :hidden?    false
                          :set-name   "Zqwk worktree display"}
                         {:hits       hits
                          :main-card? (contains? hits ["card" main-card])
                          :hidden?    (contains? hits ["table" hidden-table])
                          :set-name (some #(when (= ["table" set-table] ((juxt :model :id) %))
                                             (:display_name %))
                                          results)})))))))))))

(deftest ^:synchronized available-models-in-a-worktree-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (mt/with-temp [:model/Database  {database :id}    {:name "Zqwm database"}
                     :model/Table     {plain-table :id} {:db_id (mt/id) :name "zqwm_plain"}
                     :model/Dashboard {dashboard :id}   {:name "Zqwm main dashboard"}]
        (written! :model/Database database)
        (written! :model/Table plain-table)
        (written! :model/Dashboard dashboard)
        (do-with-worktree-index!
         (fn [_worktree-id]
           (mt/with-temp [:model/Card {wt-card :id} {:name "Zqwm worktree card"}]
             (written! :model/Card wt-card)
             (mt/with-current-user (mt/user->id :crowberto)
               (testing "the available models are the worktree's own and main's shared ones, not main's own content"
                 (is (= #{"card" "table" "database"}
                        (set (:available_models
                              (search.impl/search
                               (search.impl/search-context
                                {:search-string               "zqwm"
                                 :search-engine               "appdb"
                                 :archived?                   false
                                 :models                      search.config/all-models
                                 :calculate-available-models? true
                                 :current-user-id             (mt/user->id :crowberto)
                                 :is-superuser?               true
                                 :is-impersonated-user?       false
                                 :is-sandboxed-user?          false
                                 :is-routed-user?             false})))))))))))))))

(deftest ^:synchronized worktree-search-before-main-table-tracked-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (mt/with-temp [:model/Table {plain-table :id} {:db_id (mt/id) :name "zqwv_plain"}]
        (written! :model/Table plain-table)
        (do-with-worktree-index!
         (fn [worktree-id]
           (let [handle  (search.index/indexes-handle)
                 locked  (promise)
                 release (promise)]
             ;; as on a node that last synced before another node built main's index, and is not due to sync again
             (mc/swap! handle #(-> %
                                   (assoc mdb/default-worktree-id {:next-sync-at Long/MAX_VALUE})
                                   (assoc-in [worktree-id :next-sync-at] Long/MAX_VALUE)))
             (try
               (let [builder (future
                               (mc/with-slot-lock handle
                                 (deliver locked true)
                                 (deref release 30000 nil)))]
                 (try
                   (is (true? (deref locked 5000 false)))
                   (testing "a node that does not track main's index finds main's shared tables without the tracking lock"
                     (is (= #{["table" plain-table]}
                            (deref (future
                                     (set (map (juxt :model :id)
                                               (search.tu/search-results "zqwv" {:search-engine "appdb"}))))
                                   10000 ::blocked))))
                   (finally
                     (deliver release true)
                     (deref builder 5000 nil))))
               (finally
                 ;; so main's tracking syncs on its next read
                 (mc/swap! handle dissoc mdb/default-worktree-id))))))))))

(deftest ^:synchronized worktree-search-after-main-table-dropped-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    ;; outside a transaction, which a query of a missing table would abort on Postgres
    (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "zqwr_shared"}]
      (search.tu/with-sync-search-indexing
        (written! :model/Table table-id))
      (do-with-worktree-index!
       (fn [_worktree-id]
         (let [handle     (search.index/indexes-handle)
               main-state (get @handle mdb/default-worktree-id)]
           (mc/swap! handle assoc-in [mdb/default-worktree-id :active] :search_index__dropped_elsewhere)
           (try
             (testing "a worktree search reads main's current index table when another node has dropped the tracked one"
               (is (contains? (set (map (juxt :model :id)
                                        (search.tu/search-results "zqwr" {:search-engine "appdb"})))
                              ["table" table-id])))
             (finally
               (mc/swap! handle assoc mdb/default-worktree-id main-state)))))))))

(deftest ^:synchronized worktree-search-without-main-index-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    ;; the search runs as a test user, whom a worktree cannot create
    (mt/user->id :rasta)
    (do-with-worktree-index!
     (fn [worktree-id]
       (let [handle           (search.index/indexes-handle)
             database-indexes (mt/original-fn #'search.index/database-indexes)
             active-name      (mt/original-fn #'search.db/active-index-name)
             main-state       (get @handle mdb/default-worktree-id)]
         (try
           ;; as when main's index is not built yet
           (mc/swap! handle dissoc mdb/default-worktree-id)
           (mt/with-dynamic-fn-redefs [search.index/database-indexes (fn []
                                                                       (if (= worktree-id (mdb/worktree-id))
                                                                         (database-indexes)
                                                                         {}))
                                       search.db/active-index-name   (fn [& args]
                                                                       (when (= worktree-id (mdb/worktree-id))
                                                                         (apply active-name args)))]
             (testing "a worktree search fails as main's does when main has no index, rather than leave out shared documents"
               (is (=? {:search/index-not-found? true}
                       (try
                         (search.tu/search-results "orders" {:search-engine "appdb"})
                         nil
                         (catch Exception e
                           (u/all-ex-data e)))))))
           (finally
             (mc/swap! handle assoc mdb/default-worktree-id main-state))))))))

(deftest ^:synchronized worktree-search-after-locale-change-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (mt/user->id :rasta)
    (do-with-worktree-index!
     (fn [_worktree-id]
       ;; The first read after a build syncs, so read once here to keep the next read from syncing in the new locale.
       (search.index/active-table)
       (binding [i18n/*site-locale-override* (if (= "de" (i18n/site-locale-string)) "fr" "de")]
         (testing "this node still tracks the worktree's index of the old locale"
           (is (some? (search.index/active-table))))
         (testing "a search is unavailable until the worktree's index is built in the new locale"
           (is (=? {:search/index-not-found? true, :status-code 503}
                   (try
                     (search.tu/search-results "orders" {:search-engine "appdb"})
                     nil
                     (catch Exception e
                       (u/all-ex-data e)))))))))))

(deftest ^:synchronized worktree-search-scores-on-one-scale-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (mt/user->id :rasta)
    (let [main-table  (search.index/active-table)
          calls       (atom [])
          query-index (mt/original-fn #'metabase.search.appdb.core/query-index)]
      (mt/with-dynamic-fn-redefs [metabase.search.appdb.core/query-index
                                  (fn [table search-ctx & [_restriction percentiles-table :as more]]
                                    (swap! calls conj [(or percentiles-table table) (:scored-at search-ctx)])
                                    (apply query-index table search-ctx more))]
        (do-with-worktree-index!
         (fn [_worktree-id]
           (search.tu/search-results "orders" {:search-engine "appdb"})
           (testing "both indexes of a worktree search score view counts against main's percentiles, and recency from one time"
             (let [[[_ scored-at]] @calls]
               (is (some? scored-at))
               (is (= [[main-table scored-at] [main-table scored-at]] @calls))))))))))

(deftest ^:synchronized worktree-diagnosis-reads-shared-documents-from-main-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "zqwd_shared"}]
        (written! :model/Table table-id)
        (mt/with-test-user :crowberto
          (do-with-worktree-index!
           (fn [_worktree-id]
             (testing "a worktree diagnoses a Table it shares with main against main's index, where its search finds it"
               (is (=? {:type :candidate}
                       (#'metabase.search.appdb.core/appdb-diagnose
                        (search/search-context {:current-user-id       (mt/user->id :crowberto)
                                                :is-superuser?         true
                                                :is-impersonated-user? false
                                                :is-sandboxed-user?    false
                                                :is-routed-user?       false
                                                :archived?             false
                                                :search-string         nil
                                                :search-engine         "appdb"
                                                :models                #{"table"}})
                        "table" table-id)))))))))))

(deftest ^:synchronized failed-builds-wait-before-another-request-test
  (when config/ee-available?
    ;; committed, so the build, on a connection of its own, finds the worktree
    (worktree.tu/with-committed-worktree [worktree-id]
      (let [handle @#'search.worktree/builds-component]
        (doseq [[failure e] {"finds the lock held" (ex-info "Failed to obtain cluster lock: test" {:lock-names ["test"]})
                             "throws"              (ex-info "Index build failed: test" {})}]
          ;; the build inherits the binding, so no state outlives the test
          (mc/with-bindings {handle {:building #{}, :retry-at {}}}
            (let [builds (atom 0)]
              (mt/with-dynamic-fn-redefs [search.worktree/build-worktree-index! (fn [] (swap! builds inc) (throw e))]
                (mdb/with-worktree-scope worktree-id
                  (some-> (search.worktree/request-index-build!) deref)
                  (let [again (search.worktree/request-index-build!)]
                    (mc/swap! handle update :retry-at dissoc worktree-id)
                    (some-> (search.worktree/request-index-build!) deref)
                    (testing (str "a build that " failure " is not requested again until its delay has passed")
                      (is (= {:again nil, :builds 2}
                             {:again again, :builds @builds})))))))))))))

(deftest failed-build-delays-double-test
  (let [handle      @#'search.worktree/builds-component
        release!    #'search.worktree/release-build!
        worktree-id 1
        ;; the delay before the next build, to the nearest second, after `outcomes`
        delay-after (fn [& outcomes]
                      (mc/with-bindings {handle {:building #{}, :retry-at {}, :failures {}}}
                        (run! #(release! worktree-id %) outcomes)
                        (some-> (get-in @handle [:retry-at worktree-id])
                                (- (System/nanoTime))
                                (/ 1e9)
                                Math/round)))]
    (testing "each failure in a row doubles the delay before the next build, up to an hour"
      (is (= {:one 30, :two 60, :three 120, :cap 3600}
             {:one   (delay-after :failed)
              :two   (delay-after :failed :failed)
              :three (delay-after :failed :failed :failed)
              :cap   (apply delay-after (repeat 8 :failed))})))
    (testing "a build that finds the lock held waits 30 seconds, and leaves the count of failures alone"
      (is (= {:lock-held 30, :then-failed 60}
             {:lock-held   (delay-after :lock-held)
              :then-failed (delay-after :failed :lock-held :failed)})))
    (testing "a build that serves the worktree clears the count of failures"
      (is (= 30 (delay-after :failed :failed :built :failed))))))

(deftest ^:synchronized unserving-builds-wait-before-another-request-test
  (when config/ee-available?
    ;; committed, so the build, on a connection of its own, finds the worktree
    (worktree.tu/with-committed-worktree [worktree-id]
      (let [builds (atom 0)]
        ;; the build inherits the binding, so no state outlives the test
        (mc/with-bindings {@#'search.worktree/builds-component {:building #{}, :retry-at {}}}
          ;; as when no active engine indexes worktrees
          (mt/with-dynamic-fn-redefs [search.worktree/build-worktree-index! (fn [] (swap! builds inc) nil)
                                      search.worktree/served?               (constantly false)]
            (mdb/with-worktree-scope worktree-id
              (some-> (search.worktree/request-index-build!) deref)
              (testing "a build that leaves the worktree unserved is not requested again until its delay has passed"
                (is (= {:again nil, :builds 1}
                       {:again  (search.worktree/request-index-build!)
                        :builds @builds}))))))))))

(deftest ^:synchronized rejected-builds-release-their-claim-test
  (when config/ee-available?
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "rejected-build-test-branch"}]
      (let [shut-down (doto (Executors/newSingleThreadExecutor) (.shutdown))]
        (mdb/with-worktree-scope worktree-id
          (mt/with-dynamic-fn-redefs [search.worktree/build-executor (constantly shut-down)]
            (testing "a build that its executor rejects is logged, and the request returns nil"
              (is (= {:result nil, :logged? true}
                     (mt/with-log-messages-for-level [messages [metabase.search.worktree :error]]
                       {:result  (search.worktree/request-index-build!)
                        :logged? (boolean (some #(re-find #"Failed to submit the build" (:message %)) (messages)))})))))
          (mt/with-dynamic-fn-redefs [search.worktree/served? (constantly true)]
            (testing "a build that its executor rejects leaves the next request free to claim the build"
              (is (future? (some-> (search.worktree/request-index-build!) (doto deref)))))))))))

(deftest ^:synchronized failed-requests-leave-the-other-worktrees-builds-test
  (let [requested (atom [])]
    (mt/with-dynamic-fn-redefs [search.db/non-default-worktree-ids (constantly [101 102])
                                search.worktree/request-index-build! (fn [& _]
                                                                       (swap! requested conj (mdb/worktree-id))
                                                                       (when (= 101 (mdb/worktree-id))
                                                                         (throw (ex-info "Rejected" {}))))]
      (search.worktree/request-index-builds!)
      (testing "a worktree whose request fails does not stop the requests of the worktrees after it"
        (is (= [101 102] @requested))))))

(deftest ^:synchronized deleted-worktrees-are-not-built-test
  (when config/ee-available?
    (let [worktree-id (t2/insert-returning-pk! :model/RemoteSyncWorktree {:branch (str "deleted-" (random-uuid))})
          builds      (atom 0)]
      (mdb/with-worktree-scope worktree-id
        (mt/with-dynamic-fn-redefs [search.worktree/served?               (constantly false)
                                    search.worktree/build-worktree-index! (fn [] (swap! builds inc) nil)]
          (t2/delete! :model/RemoteSyncWorktree :id worktree-id)
          (some-> (search.worktree/request-index-build!) deref)
          (testing "a worktree deleted before its build runs is not built"
            (is (zero? @builds))))))))

(deftest ^:synchronized builds-start-from-an-empty-pending-index-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    ;; the card's creator, whom a worktree cannot create
    (mt/user->id :rasta)
    (do-with-worktree-index!
     (fn [_worktree-id]
       (let [card-id (t2/insert-returning-pk! :model/Card (assoc (mt/with-temp-defaults :model/Card)
                                                                 :name "zqwp stale card"))]
         ;; as a failed build leaves its pending index, with a card deleted since
         (search.index/maybe-create-pending!)
         (search.index/index-docs! :search/reindexing (search.ingestion/searchable-documents))
         (binding [search.ingestion/*disable-updates* true]
           (t2/delete! :model/Card :id card-id))
         (search/build-worktree-index!)
         (testing "a build indexes from an empty pending index, not one a failed build left"
           (is (not (contains? (indexed-ids (search.index/active-table) "card") (str card-id))))))))))

(deftest ^:synchronized builds-recover-from-a-pending-index-with-no-table-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (do-with-worktree-index!
     (fn [_worktree-id]
       (let [active (search.index/active-table)]
         ;; as a crash between inserting a pending index's metadata and creating its table leaves it
         (t2/insert! :model/SearchIndexMetadata {:engine     :appdb
                                                 :version    (search.spec/effective-index-version)
                                                 :lang_code  (i18n/site-locale-string)
                                                 :status     :pending
                                                 :index_name (str "search_index__no_table_" (u/generate-nano-id))})
         (search.index/sync-tracking-atoms!)
         (testing "a build discards the metadata of a pending index whose table is missing, and builds"
           (search/build-worktree-index!)
           (is (not= active (search.index/active-table)))))))))

(deftest ^:synchronized rebuilds-are-coalesced-test
  (when config/ee-available?
    (worktree.tu/with-committed-worktree [rebuilt-id]
      (worktree.tu/with-committed-worktree [new-id]
        (let [started (promise)
              release (promise)
              builds  (atom [])]
          (mt/with-dynamic-fn-redefs [search.worktree/served?               (constantly false)
                                      search.worktree/build-worktree-index! (fn []
                                                                              (swap! builds conj (mdb/worktree-id))
                                                                              (when (= rebuilt-id (mdb/worktree-id))
                                                                                (deliver started true)
                                                                                @release)
                                                                              nil)]
            (let [rebuild! #(mdb/with-worktree-scope rebuilt-id
                              (search.worktree/request-index-build! {:rebuild? true}))
                  running  (rebuild!)
                  _        (is (true? (deref started 10000 ::timed-out)))
                  queued   (rebuild!)]
              (try
                (testing "a rebuild requested while one of the worktree is queued adds nothing"
                  (is (some? queued))
                  (is (nil? (rebuild!))))
                ;; The rebuild holds its worktree's build lock while it runs. The first build takes the lock of its own
                ;; worktree, which it tries only once.
                (testing "a first build of another worktree does not wait behind a running rebuild, on its executor or its lock"
                  (is (not= ::waited (deref (mdb/with-worktree-scope new-id
                                              (search.worktree/request-index-build!))
                                            10000 ::waited)))
                  ;; a build that lost the lock would finish too, without building
                  (is (= 1 (count (filter #{new-id} @builds)))))
                (finally
                  (deliver release true)))
              @running
              @queued
              (testing "the running rebuild and the one queued behind it both build"
                (is (= 2 (count (filter #{rebuilt-id} @builds))))))))))))

;; The real lock does not do here: on H2 it blocks, and ignores `:retry-config`.
(deftest ^:synchronized held-build-lock-test
  (when config/ee-available?
    (worktree.tu/with-committed-worktree [worktree-id]
      (let [handle @#'search.worktree/builds-component
            lock   (#'search.worktree/build-lock worktree-id)
            held   (fn [rebuild?]
                     (mc/with-bindings {handle {:building #{}, :retry-at {}, :failures {}, :rebuild-queued #{}}}
                       (let [options (atom [])]
                         (mt/with-dynamic-fn-redefs [search.worktree/served?                     (constantly false)
                                                     cluster-lock/do-with-detached-cluster-lock (fn [opts _thunk]
                                                                                                  (swap! options conj opts)
                                                                                                  (throw (ex-info "Failed to obtain cluster lock: test"
                                                                                                                  {:lock-names [(str lock)]})))]
                           (let [logs (mt/with-log-messages-for-level [messages [metabase.search.worktree :debug]]
                                        (some-> (mdb/with-worktree-scope worktree-id
                                                  (search.worktree/request-index-build! {:rebuild? rebuild?}))
                                                deref)
                                        (messages))]
                             {:options  @options
                              :levels   (into #{} (comp (filter #(re-find #"lock|Failed to build" (:message %)))
                                                        (map :level))
                                              logs)
                              :retry?   (contains? (:retry-at @handle) worktree-id)
                              :queued?  (contains? (:rebuild-queued @handle) worktree-id)})))))]
        (testing "each worktree's builds take a lock of their own"
          (is (not= lock (#'search.worktree/build-lock (inc worktree-id)))))
        (testing "a first build tries its worktree's lock once, and when another build holds it, waits and logs at debug"
          (is (= {:options [{:lock lock, :retry-config {:max-retries 0}}]
                  :levels  #{:debug}
                  :retry?  true
                  :queued? false}
                 (held false))))
        (testing "a rebuild gets the lock's retries, and when it still cannot take the lock, logs at error"
          (is (= {:options [{:lock lock}]
                  :levels  #{:error}
                  :retry?  false
                  :queued? false}
                 (held true))))))))

(deftest ^:synchronized worktree-build-leaves-out-rejected-documents-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (do-with-worktree-index!
       (fn [_]
         (mt/with-temp [:model/Card {rejected-id :id} {:name "Rejected worktree card"}
                        :model/Card {kept-id :id}     {:name "Kept worktree card"}]
           (let [upsert!     specialization/batch-upsert-unless-newer!
                 failing-on  (fn [rejected? state]
                               (fn [conn table entries since]
                                 (if (some rejected? entries)
                                   (throw (sql-error state))
                                   (upsert! conn table entries since))))
                 card?       (fn [id] #(= ["card" (str id)] [(:model %) (str (:model_id %))]))
                 ;; The specialization is a multimethod, which with-dynamic-fn-redefs cannot proxy.
                 build!      (fn [rejected? state]
                               (with-redefs [specialization/batch-upsert-unless-newer! (failing-on rejected? state)]
                                 (search/build-worktree-index!)))
                 indexed     #(indexed-ids (search.index/active-table) "card")]
             (doseq [state ["23505" "22001" "54000"]]
               (testing (str "a document rejected with SQLSTATE " state " is left out, and the rest of its batch is kept")
                 (build! (card? rejected-id) state)
                 (is (contains? (indexed) (str kept-id)))
                 (is (not (contains? (indexed) (str rejected-id))))))
             (testing "a build goes on however many documents the app DB rejects"
               (let [active (search.index/active-table)]
                 (build! #(= "card" (:model %)) "22001")
                 (is (not= active (search.index/active-table)))
                 (is (empty? (indexed)))))
             (testing "an error that is not about the document, such as a deadlock, fails the build"
               (let [active (search.index/active-table)]
                 (is (thrown-with-msg? Exception #"Simulated app DB error"
                                       (build! (card? rejected-id) "40001")))
                 (is (= active (search.index/active-table))))))))))))

(deftest ^:synchronized builds-do-not-wait-behind-quick-tasks-test
  (when config/ee-available?
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "build-executor-test-branch"}]
      (let [release (promise)
            blocker (quick-task/submit-task! #(deref release))]
        (try
          (mt/with-dynamic-fn-redefs [search.worktree/served?              (constantly false)
                                      search.worktree/build-worktree-index! (constantly {})]
            (testing "a worktree's build runs while a quick task, such as a database sync, is still running"
              (is (not= ::waited (deref (mdb/with-worktree-scope worktree-id
                                          (search.worktree/request-index-build!))
                                        10000 ::waited)))))
          (finally
            (deliver release true)
            @blocker))))))

(deftest ^:synchronized search-while-the-worktree-index-builds-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (worktree.tu/with-worktree [worktree-id]
      ;; no build starts, so the worktree has no index
      (mt/with-dynamic-fn-redefs [search.worktree/request-index-build! (constantly nil)]
        (testing "app search in a worktree whose index is being built is unavailable, and says so"
          (is (= "Search is unavailable in this worktree until its search index is built. Try again shortly."
                 (mt/user-http-request :crowberto :get 503 "search" (worktree.tu/worktree-request-options worktree-id)
                                       :q "orders"))))))))

(deftest ^:synchronized requested-builds-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (worktree.tu/with-committed-worktree [worktree-id]
      (mdb/with-worktree-scope worktree-id
        (let [build (search.worktree/request-index-build!)
              again (search.worktree/request-index-build!)]
          (testing "a worktree's index is built on another thread, once however often it is requested meanwhile"
            (is (= {:first-build? true, :second-build? false, :served? true}
                   {:first-build?  (future? build)
                    :second-build? (future? again)
                    :served?       (do @build (search.worktree/served?))}))))))))

(defn- build-requests!
  "The worktrees for which `thunk` requests the expected kind of build."
  [rebuild? thunk]
  (let [requests (atom [])]
    (mt/with-dynamic-fn-redefs [search.worktree/request-index-build!
                                (fn [& [opts]]
                                  (when (= rebuild? (boolean (:rebuild? opts)))
                                    (swap! requests conj (mdb/worktree-id))))]
      (thunk))
    @requests))

(deftest ^:synchronized builds-requested-ahead-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (worktree.tu/with-committed-worktree [worktree-id]
      (worktree.tu/with-committed-worktree [other-worktree-id]
        (let [worktree-ids                   [worktree-id other-worktree-id]
              requests-every-other-worktree? (every-pred #(every? (set %) worktree-ids)
                                                         #(not-any? #{mdb/default-worktree-id} %))]
          ;; outside tests, where a worktree's creation requests no build
          (with-redefs [config/is-test? false]
            (testing "creating a worktree requests its index's build"
              (is (= [worktree-id]
                     (build-requests! false #(events/publish-event! :event/remote-sync-worktree-create
                                                                    {:worktree-id worktree-id})))))
            (testing "a worktree created in a transaction is built once it commits, and not when it rolls back"
              (let [create! #(events/publish-event! :event/remote-sync-worktree-create {:worktree-id worktree-id})]
                (is (= {:committed [worktree-id], :rolled-back []}
                       {:committed   (build-requests! false #(t2/with-transaction [_conn] (create!)))
                        :rolled-back (build-requests! false #(t2/with-transaction [_conn nil {:rollback-only true}]
                                                               (create!)))})))))
          (testing "initializing or rebuilding main's index requests the build of each other worktree's index"
            (is (=? {:init    requests-every-other-worktree?
                     :reindex requests-every-other-worktree?}
                    {:init    (build-requests! false #(search/init-index!))
                     :reindex (build-requests! true #(deref (search/reindex! {:async? false})))})))
          (testing "changing the site locale requests a rebuild of each other worktree's index"
            (let [change-locale! #(binding [search.ingestion/*force-sync* true]
                                    (events/publish-event! :event/setting-update {:details {:key :site-locale}}))]
              (is (requests-every-other-worktree? (build-requests! true change-locale!))))))))))

(deftest ^:synchronized builds-after-a-locale-change-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (worktree.tu/with-committed-worktree [worktree-id]
      (mdb/with-worktree-scope worktree-id
        @(search.worktree/request-index-build!)
        ;; read through the tracking, which then holds off its next sync for minutes, as on a running node
        (let [old-index (search.index/active-table)]
          (binding [i18n/*site-locale-override* (if (= "de" (i18n/site-locale-string)) "fr" "de")]
            @(search.worktree/request-index-build!)
            (testing "a build after a change of the site locale builds the worktree's index in the new locale"
              (is (=? {:old-index some?
                       :active    (every-pred some? #(not= old-index %))}
                      {:old-index old-index
                       :active    (:active (#'search.index/database-indexes))})))))))))

(deftest ^:synchronized rebuild-after-returning-to-locale-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (mt/initialize-if-needed! :test-users)
    (search.index/ensure-ready!)
    (worktree.tu/with-committed-worktree [worktree-id]
      (mdb/with-worktree-scope worktree-id
        @(search.worktree/request-index-build!)
        (let [original (search.index/active-table)
              cards    #(indexed-ids (search.index/active-table) "card")
              ;; Commit the card so the background rebuild can read it on its own connection.
              card-id  (binding [i18n/*site-locale-override* (if (= "de" (i18n/site-locale-string)) "fr" "de")]
                         @(search.worktree/request-index-build! {:rebuild? true})
                         (let [id (t2/insert-returning-pk! :model/Card (mt/with-temp-defaults :model/Card))]
                           (search.tu/with-sync-search-indexing
                             (written! :model/Card id))
                           (is (contains? (cards) (str id)))
                           id))]
          (testing "an ordinary request reuses the active index"
            @(search.worktree/request-index-build!)
            (is (= original (search.index/active-table))))
          (testing "rebuilding includes writes made while another locale was active"
            @(search.worktree/request-index-build! {:rebuild? true})
            (is (contains? (cards) (str card-id)))))))))

(defn- insert-segment-and-measure!
  "Insert, committed, a Segment and a Measure on the Table `table-id` in this thread's worktree, and index them there.
  Returns their ids."
  [table-id]
  (let [mp    (lib-be/application-database-metadata-provider (t2/select-one-fn :db_id :model/Table :id table-id))
        query (lib/query mp (lib.metadata/table mp table-id))
        ids   [(insert! :model/Segment {:name "Worktree fanout segment" :definition (lib/filter query (lib/= 1 1))})
               (insert! :model/Measure {:name "Worktree fanout measure" :definition (lib/aggregate query (lib/count))})]]
    (written! :model/Segment (first ids))
    (written! :model/Measure (second ids))
    ids))

(deftest ^:synchronized main-table-changes-reach-worktree-segments-and-measures-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (let [table-id (insert! :model/Table {:db_id (mt/id) :name "worktree_fanout_table"})]
        (try
          (do-with-worktree-index!
           (fn [_worktree-id]
             (let [[segment-id measure-id] (insert-segment-and-measure! table-id)
                   wt-index                (search.index/active-table)]
               (mdb/with-default-worktree-scope
                 (table/update-tables! [{:id table-id :display_name "Renamed in main"}]))
               (testing "main renaming a Table refreshes the worktree's Segment and Measure documents on it"
                 (is (= ["Renamed in main" "Renamed in main"]
                        [(:table_display_name (legacy-input wt-index "segment" segment-id))
                         (:table_display_name (legacy-input wt-index "measure" measure-id))])))
               (mdb/with-default-worktree-scope
                 (mt/with-temporary-setting-values [git-sync-url  "https://github.com/example/example.git"
                                                    git-sync-type :read-only]
                   (table/update-tables! [{:id table-id :display_name "Renamed while read-only"}])))
               (testing "a rename on a read-only instance reaches the indexes its worktrees already have"
                 (is (= "Renamed while read-only"
                        (:table_display_name (legacy-input wt-index "segment" segment-id))))))))
          (finally
            (table/delete-tables! [table-id])))))))

(deftest ^:synchronized main-database-changes-and-delete-reach-worktree-only-tables-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (let [db-id    (insert! :model/Database {:name "Worktree only before"})
            ;; Hidden in main, so main's index holds no document of it
            table-id (insert! :model/Table {:db_id db-id :name "worktree_only_table" :data_layer :hidden})]
        (try
          (do-with-worktree-index!
           (fn [_worktree-id]
             (written! :model/TableUserSettings (insert! :model/TableUserSettings {:table_id       table-id
                                                                                   :data_layer     :internal
                                                                                   :data_layer_set true}))
             (let [wt-index (search.index/active-table)]
               (testing "only the worktree's index holds a document of the Table"
                 (is (= [true false]
                        [(in-index? wt-index "table" table-id)
                         (mdb/with-default-worktree-scope (in-index? (search.index/active-table) "table" table-id))])))
               (mdb/with-default-worktree-scope
                 (database/update-databases! [{:id db-id :name "Worktree only after"}]))
               (testing "main renaming the Database refreshes the worktree's document of the Table"
                 (is (= "Worktree only after" (:database_name (legacy-input wt-index "table" table-id)))))
               (mdb/with-default-worktree-scope
                 (database/delete-databases! [db-id]))
               (testing "main deleting the Database removes the worktree's document of the Table"
                 (is (false? (in-index? wt-index "table" table-id)))))))
          (finally
            (when (t2/exists? :model/Database :id db-id)
              (database/delete-databases! [db-id]))))))))

(deftest ^:synchronized worktree-table-changes-reach-main-and-other-worktrees-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (search.tu/with-sync-search-indexing
      (let [table-id   (insert! :model/Table {:db_id (mt/id) :name "worktree_shared_write_table"})
            created-id (atom nil)
            main-input #(mdb/with-default-worktree-scope (legacy-input (search.index/active-table) "table" %))]
        (try
          (written! :model/Table table-id)
          (do-with-worktree-index!
           (fn [_other-worktree-id]
             (let [[segment-id] (insert-segment-and-measure! table-id)
                   other-index  (search.index/active-table)]
               (do-with-worktree-index!
                (fn [_worktree-id]
                  (reset! created-id (:id (first (table/create-tables! [{:db_id  (mt/id)
                                                                         :name   "worktree_created_table"
                                                                         :active true}]))))
                  (table/update-tables! [{:id table-id :display_name "Renamed in a worktree"}])))
               (testing "a Table created in a worktree, which every worktree shares, gets a document in main"
                 (is (some? (main-input @created-id))))
               (testing "a worktree's write to a Table refreshes main's document of it"
                 (is (= "Renamed in a worktree" (:display_name (main-input table-id)))))
               (testing "and the other worktrees' Segment documents on it"
                 (is (= "Renamed in a worktree"
                        (:table_display_name (legacy-input other-index "segment" segment-id))))))))
          (finally
            (table/delete-tables! (cond-> [table-id] @created-id (conj @created-id)))))))))
