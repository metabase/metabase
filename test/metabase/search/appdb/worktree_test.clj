(ns metabase.search.appdb.worktree-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.events.core :as events]
   [metabase.global-system.mutable-component :as mc]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.config :as search.config]
   [metabase.search.core :as search]
   [metabase.search.engine :as search.engine]
   [metabase.search.impl :as search.impl]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.test-util :as search.tu]
   [metabase.search.worktree :as search.worktree]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.i18n :as i18n]
   [metabase.util.json :as json]
   [metabase.util.quick-task :as quick-task]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent Executors RejectedExecutionException)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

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

(defn- indexed-ids
  "The ids of the `search-model` documents in the index `table`."
  [table search-model]
  (t2/select-fn-set :model_id table :model search-model))

(defn- display-data
  "The `display_data` of the `search-model` document with `id` in the index `table`, or nil."
  [table search-model id]
  (some-> (t2/select-one-fn :display_data table :model search-model :model_id (str id)) json/decode+kw))

(defn- written!
  "Queue the search updates that the write of the `model` row with `id`, as it is now, makes in this thread's worktree,
  as the search event handler does. `mt/with-temp` and `t2/update!` publish no lifecycle events."
  [model id]
  (search/bulk-update! [(t2/select-one model :id id)]))

(defn- do-with-worktree-index!
  "Call `f` with the id of a new worktree, inside its scope, after building its index. Deletes the worktree afterwards,
  and sweeps its index."
  [f]
  (let [worktree-id (t2/insert-returning-pk! :model/RemoteSyncWorktree {:branch (str "search-test-" (random-uuid))})]
    (try
      (mdb/with-worktree-scope worktree-id
        (search/build-worktree-index!)
        (f worktree-id))
      (finally
        (t2/delete! :model/RemoteSyncWorktree :id worktree-id)
        (search.index/delete-obsolete-tables!)))))

(defn- ids [xs] (set (map str xs)))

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
      (mt/with-temp [:model/Table {plain-table :id} {:db_id (mt/id) :name "worktree_fanout_plain"}
                     :model/Table {set-table :id}   {:db_id (mt/id) :name "worktree_fanout_set"}
                     :model/Table {unset-table :id} {:db_id (mt/id) :name "worktree_fanout_unset"}]
        (do-with-worktree-index!
         (fn [_worktree-id]
           (let [wt-index  (search.index/active-table)
                 table-ids #(into #{}
                                  (filter (ids [plain-table set-table unset-table]))
                                  (indexed-ids wt-index "table"))]
             (mdb/with-default-worktree-scope
               (mt/with-temp [:model/TableUserSettings {settings-id :id}       {:table_id     set-table
                                                                                :is_published true}
                              :model/TableUserSettings {unset-settings-id :id} {:table_id    unset-table
                                                                                :description "set"}]
                 (written! :model/TableUserSettings settings-id)
                 (written! :model/TableUserSettings unset-settings-id)
                 (written! :model/Table plain-table)
                 (testing "main publishing a table gives each worktree its own document of it, and nothing else"
                   (is (= (ids [set-table unset-table]) (table-ids))))
                 (t2/delete! :model/TableUserSettings :id unset-settings-id)
                 (written! :model/Table unset-table)
                 (testing "main dropping a table's settings row removes the worktree's own document of it"
                   (is (= (ids [set-table]) (table-ids))))
                 (t2/update! :model/Table :id set-table {:description "described in main"})
                 (written! :model/Table set-table)
                 (testing "main's change to a table a worktree holds reaches the worktree's document"
                   (is (=? {:description "described in main"}
                           (display-data wt-index "table" set-table))))
                 (testing "main deleting a table removes the worktree's document of it"
                   (let [table (t2/select-one :model/Table :id set-table)]
                     (t2/delete! :model/TableUserSettings :id settings-id)
                     (t2/delete! :model/Table :id set-table)
                     (search/bulk-update! [table]))
                   (is (= #{} (table-ids)))))))))))))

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
                      (mt/with-temp [:model/TableUserSettings {settings-id :id} {:table_id     set-table
                                                                                 :is_published true}]
                        (mt/with-dynamic-fn-redefs [search.ingestion/update! failing-update!]
                          (let [result   (mt/with-log-messages-for-level [messages :error]
                                           {:thrown   (try
                                                        (written! :model/TableUserSettings settings-id)
                                                        nil
                                                        (catch Exception e e))
                                            :messages (messages)})
                                other-id (first (remove #{@failed} [worktree-a worktree-b]))]
                            (testing "a failure in one worktree is logged, and the other worktree still gets the change"
                              (is (=? {:thrown   nil
                                       :messages [{:level   :error
                                                   :message (str "Failed to apply the default worktree's changes to"
                                                                 " Tables to the search index of worktree " @failed)}]
                                       :failed   #{}
                                       :other    (ids [set-table])}
                                      (assoc result
                                             :failed (table-ids @failed)
                                             :other  (table-ids other-id))))))))))))))))))))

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
               (testing "a search finds the worktree's content and main's shared tables once each, not hidden tables"
                 (is (=? {:hits     {["card" wt-card]       1
                                     ["table" plain-table]  1
                                     ["table" set-table]    1}
                          :hidden?  false
                          :set-name "Zqwk worktree display"}
                         {:hits     hits
                          :hidden?  (contains? hits ["table" hidden-table])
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
                                 :archived                    false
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
         (fn [_worktree-id]
           (let [handle (search.index/indexes-handle)]
             ;; as on a node that last synced before another node built main's index, and is not due to sync again
             (mc/swap! handle assoc mdb/default-worktree-id {:next-sync-at Long/MAX_VALUE})
             (try
               (testing "a worktree search finds main's shared tables when this node tracks no index table of main's"
                 (is (= #{["table" plain-table]}
                        (set (map (juxt :model :id) (search.tu/search-results "zqwv" {:search-engine "appdb"}))))))
               (finally
                 ;; so main's tracking syncs on its next read
                 (mc/swap! handle dissoc mdb/default-worktree-id))))))))))

(deftest ^:synchronized worktree-search-after-main-table-dropped-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    ;; outside a transaction, which a query of a missing table would abort on Postgres
    (do-with-worktree-index!
     (fn [_worktree-id]
       (let [handle (search.index/indexes-handle)
             gone   :search_index__dropped_elsewhere]
         (mc/swap! handle assoc-in [mdb/default-worktree-id :active] gone)
         (testing "a worktree search re-syncs main's index table when another node has dropped the tracked one"
           (is (=? {:results sequential?, :main-active #(not= gone %)}
                   {:results     (search.tu/search-results "orders" {:search-engine "appdb"})
                    :main-active (get-in @handle [mdb/default-worktree-id :active])}))))))))

(deftest ^:synchronized failed-builds-wait-before-another-request-test
  (when config/ee-available?
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "failed-build-test-branch"}]
      (let [builds (atom 0)
            handle @#'search.worktree/builds-component]
        (mt/with-dynamic-fn-redefs [search.worktree/build-worktree-index!
                                    (fn []
                                      (swap! builds inc)
                                      (throw (ex-info "Failed to obtain cluster lock: test" {:lock-names ["test"]})))]
          (mdb/with-worktree-scope worktree-id
            (some-> (search.worktree/request-index-build!) deref)
            (let [again (search.worktree/request-index-build!)]
              (mc/swap! handle update :retry-at dissoc worktree-id)
              (some-> (search.worktree/request-index-build!) deref)
              (testing "a build that fails is not requested again until its delay has passed"
                (is (= {:again nil, :builds 2}
                       {:again again, :builds @builds}))))))))))

(deftest ^:synchronized rejected-builds-release-their-claim-test
  (when config/ee-available?
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "rejected-build-test-branch"}]
      (let [shut-down (doto (Executors/newSingleThreadExecutor) (.shutdown))]
        (mdb/with-worktree-scope worktree-id
          (mt/with-dynamic-fn-redefs [search.worktree/build-executor (constantly shut-down)]
            (is (thrown? RejectedExecutionException (search.worktree/request-index-build!))))
          (mt/with-dynamic-fn-redefs [search.worktree/served? (constantly true)]
            (testing "a build that its executor rejects leaves the next request free to claim the build"
              (is (future? (some-> (search.worktree/request-index-build!) (doto deref)))))))))))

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
          (is (= "Search is unavailable in this worktree while its search index is being built. Try again in a moment."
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
  "The worktrees in which [[search.worktree/request-index-build!]] is called while `thunk` runs."
  [thunk]
  (let [requests (atom [])]
    (mt/with-dynamic-fn-redefs [search.worktree/request-index-build! #(swap! requests conj (mdb/worktree-id))]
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
          (testing "creating a worktree requests its index's build"
            (is (= [worktree-id]
                   (build-requests! #(events/publish-event! :event/remote-sync-worktree-create
                                                            {:worktree-id worktree-id})))))
          (testing "a worktree created in a transaction is built once it commits, and not when it rolls back"
            (let [create! #(events/publish-event! :event/remote-sync-worktree-create {:worktree-id worktree-id})]
              (is (= {:committed [worktree-id], :rolled-back []}
                     {:committed   (build-requests! #(t2/with-transaction [_conn] (create!)))
                      :rolled-back (build-requests! #(t2/with-transaction [_conn nil {:rollback-only true}]
                                                       (create!)))}))))
          (testing "initializing or rebuilding main's index requests the build of each other worktree's index"
            (is (=? {:init    requests-every-other-worktree?
                     :reindex requests-every-other-worktree?}
                    {:init    (build-requests! #(search/init-index!))
                     :reindex (build-requests! #(deref (search/reindex! {:async? false})))})))
          (when (contains? #{:mysql :postgres} (mdb/db-type))
            (testing "changing the site locale requests the build of each other worktree's index"
              (is (every? (set (build-requests! #(binding [search.ingestion/*force-sync* true]
                                                   (events/publish-event! :event/setting-update
                                                                          {:details {:key :site-locale}}))))
                          worktree-ids)))))))))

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
