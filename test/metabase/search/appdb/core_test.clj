(ns metabase.search.appdb.core-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.audit-app.events.audit-log]
   [metabase.config.core :as config]
   [metabase.events.core :as events]
   [metabase.global-system.mutable-component :as mc]
   [metabase.lib.core :as lib]
   [metabase.queries.models.card :as card]
   [metabase.search.appdb.core :as search.appdb]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.core :as search]
   [metabase.search.db :as search.db]
   [metabase.search.engine :as search.engine]
   [metabase.search.impl :as search.impl]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.lease :as search.lease]
   [metabase.search.permissions :as search.permissions]
   [metabase.search.spec :as search.spec]
   [metabase.search.test-util :as search.tu]
   [metabase.search.worktree :as search.worktree]
   [metabase.system.core :as system]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.tracing.core :as tracing]
   [metabase.tracing.test-util :as tracing.tu]
   [metabase.util.i18n :as i18n]
   [metabase.util.quick-task :as quick-task]
   [toucan2.connection :as t2.conn]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent Callable ExecutorService TimeUnit)))

(set! *warn-on-reflection* true)

(comment metabase.audit-app.events.audit-log/keep-me)

(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- search-catching!
  "Search the appdb index with the tracking state `tracked`. Returns the results, or the exception that the search
  throws."
  [tracked]
  (mc/reset! (search.index/indexes-handle) {mdb/default-worktree-id tracked})
  (try
    (vec (search.tu/search-results "orders" {:search-engine "appdb"}))
    (catch Exception e
      e)))

(defn- search-with-tracking!
  "[[search-catching!]], where a sync of the tracking state finds `synced`."
  [tracked synced]
  (mt/with-dynamic-fn-redefs [search.index/sync-tracking-atoms! (fn []
                                                                  (mc/reset! (search.index/indexes-handle)
                                                                             {mdb/default-worktree-id synced})
                                                                  synced)]
    (search-catching! tracked)))

(deftest results-sync-the-tracking-state-test
  (search.tu/with-temp-index-table
    (let [table (search.index/active-table)
          gone  :search_index__gone]
      (testing "an index that a sync finds serves the query"
        (is (vector? (search-with-tracking! {:active nil} {:active table}))))
      (testing "when the tracked table is gone, the index that a sync finds serves the query"
        (is (vector? (search-with-tracking! {:active gone} {:active table}))))
      (testing "with no index after a sync, the search says that the index is not found"
        (let [e (search-with-tracking! {:active nil} {})]
          (is (search/index-not-found? e))
          (is (nil? (ex-cause e)))))
      (testing "when the tracked table is gone and a sync finds no index, the query failure is the cause"
        (let [e (search-with-tracking! {:active gone} {})]
          (is (search/index-not-found? e))
          (is (some? (ex-cause e)))))
      (testing "when the tracked table exists, a failed query is rethrown unchanged, even if a sync finds no index"
        (mt/with-dynamic-fn-redefs [search.db/scored-search-rows (fn [& _] (throw (ex-info "Boom" {})))]
          (let [e (search-with-tracking! {:active table} {})]
            (is (= "Boom" (ex-message e)))
            (is (not (search/index-not-found? e))))))
      (testing "when the sync after a failed query fails too, the query error is thrown, with the sync error suppressed"
        (mt/with-dynamic-fn-redefs [search.db/scored-search-rows       (fn [& _] (throw (ex-info "Boom" {})))
                                    search.index/sync-tracking-atoms! (fn [] (throw (ex-info "Sync failed" {})))]
          (let [^Throwable e (search-catching! {:active table})]
            (is (= "Boom" (ex-message e)))
            (is (= ["Sync failed"] (map ex-message (.getSuppressed e))))))))))

(deftest stale-index-recovery-inside-transaction-test
  (when (= :postgres (mdb/db-type))
    (search.tu/with-temp-index-table
      (let [table (search.index/active-table)
            gone  :search_index__gone]
        (testing "a search that queries a gone index recovers, and the transaction goes on"
          (t2/with-transaction [_conn]
            (is (vector? (search-with-tracking! {:active gone} {:active table})))
            (is (= [{:ok 1}] (t2/query {:select [[[:inline 1] :ok]]})))))
        (testing "any caller of do-with-active-table recovers from a gone index, and the transaction goes on"
          (t2/with-transaction [_conn]
            (mc/reset! (search.index/indexes-handle) {mdb/default-worktree-id {:active gone}})
            (mt/with-dynamic-fn-redefs [search.index/sync-tracking-atoms!
                                        (fn []
                                          (mc/reset! (search.index/indexes-handle) {mdb/default-worktree-id {:active table}})
                                          {:active table})]
              (is (= {:count [{:n 0}], :ok [{:ok 1}]}
                     {:count (search.index/do-with-active-table
                              #(t2/query {:select [[[:count :*] :n]], :from [%], :where [:= :model "no-such-model"]}))
                      :ok    (t2/query {:select [[[:inline 1] :ok]]})})))))))))

(deftest ^:parallel keyword-queries-run-as-separate-searches-test
  (testing "appdb keeps Metabot's keyword queries apart, so each is searched, scored and prefixed on its own"
    (is (= ["orders" "monthly revenue"]
           (search.engine/disjunction :search.engine/appdb ["orders" "monthly revenue"]))))
  (testing "appdb has no disjunction of its own, whatever the app DB"
    (is (= (get-method search.engine/disjunction :default)
           (get-method search.engine/disjunction :search.engine/appdb)))))

(deftest ^:parallel merge-by-score-test
  (let [results        (fn [rows] (for [[model id score] rows] {:model model, :id id, :score score}))
        merge-by-score (fn [xs ys]
                         (map (juxt :model :id)
                              (#'search.appdb/merge-by-score (results xs) (results ys))))]
    (testing "two lists, each best first, interleave best first"
      (is (= [["table" 1] ["card" 1] ["table" 2] ["card" 2] ["card" 3]]
             (merge-by-score [["card" 1 8] ["card" 2 4] ["card" 3 1]] [["table" 1 9] ["table" 2 5]]))))
    (testing "on a tie, results sort by model, then by textual model ID, as the index sorts them"
      (is (= [["database" 2] ["table" 7] ["card" 10] ["card" 9]]
             (merge-by-score [["table" 7 5] ["card" 10 3]] [["database" 2 5] ["card" 9 3]]))))
    (testing "an empty list leaves the other as it is"
      (is (= {:no-ys [["card" 1] ["card" 2]], :no-xs [["card" 3] ["card" 4]], :neither []}
             {:no-ys   (merge-by-score [["card" 1 2] ["card" 2 1]] [])
              :no-xs   (merge-by-score [] [["card" 3 2] ["card" 4 1]])
              :neither (merge-by-score [] [])})))))

(deftest locale-change-reindexes-after-commit-test
  (when (contains? #{:mysql :postgres} (mdb/db-type))
    (let [reindex-connectable (promise)]
      (with-redefs [search.engine/reindex! (fn [& _] (deliver reindex-connectable t2.conn/*current-connectable*))]
        (t2/with-transaction [_conn]
          (events/publish-event! :event/setting-update {:details {:key :site-locale}})
          (is (not (realized? reindex-connectable))))
        (is (nil? (deref reindex-connectable 5000 ::timed-out)))))))

(deftest ^:synchronized locale-change-coalesces-concurrent-reindexes-test
  (when (search.engine/supported-engine? :search.engine/appdb)
    (let [original-locale           (or (system/site-locale) "en")
          [loc-a loc-b]             (take 2 (remove #{original-locale} ["en_US" "es_ES" "de"]))
          ^ExecutorService executor (#'search.appdb/new-locale-reindex-executor)
          orig-reindex!             search.engine/reindex!
          first-started             (promise)
          release-first             (promise)
          second-done               (promise)
          in-flight                 (atom 0)
          max-concurrent            (atom 0)
          total-reindexes           (atom 0)
          worktree-requests         (atom 0)
          seen-locales              (atom [])]
      (try
        (binding [search.spec/*testing-only-index-version-hash* (str (random-uuid))]
          (mc/with-bindings {@#'search.appdb/locale-reindex-executor-component executor}
            (with-redefs [search.engine/reindex!
                          (fn [& args]
                            (if (identical? executor @@#'search.appdb/locale-reindex-executor-component)
                              (let [active (swap! in-flight inc)
                                    n      (swap! total-reindexes inc)]
                                (swap! max-concurrent max active)
                                (try
                                  (swap! seen-locales conj (i18n/site-locale-string))
                                  (when (= 1 n)
                                    (deliver first-started true)
                                    (deref release-first 5000 ::timed-out))
                                  (finally
                                    (swap! in-flight dec))))
                              (apply orig-reindex! args)))]
              (mt/with-dynamic-fn-redefs [search.worktree/request-index-builds!
                                          (fn [& _]
                                            (when (>= (swap! worktree-requests inc) 2)
                                              (deliver second-done true)))]
                (mt/with-log-messages-for-level [messages [metabase.search.appdb.core :error]]
                  (try
                    (system/site-locale! loc-a)
                    (is (true? (deref first-started 5000 ::timed-out)))
                    (doseq [locale [loc-b loc-a loc-b loc-a original-locale]]
                      (system/site-locale! locale))
                    (deliver release-first true)
                    (is (true? (deref second-done 5000 ::timed-out)))
                    (.shutdown executor)
                    (is (.awaitTermination executor 5 TimeUnit/SECONDS))
                    (is (= 1 @max-concurrent))
                    (is (= 2 @total-reindexes))
                    (is (= 2 @worktree-requests))
                    (is (= original-locale (last @seen-locales)))
                    (is (empty? (messages)))
                    (finally
                      (deliver release-first true)
                      (.shutdownNow executor)
                      (.awaitTermination executor 5 TimeUnit/SECONDS))))))))
        (finally
          (binding [search.ingestion/*disable-updates* true]
            (system/site-locale! original-locale)))))))

(deftest ^:synchronized locale-change-skips-disabled-updates-test
  (when (search.engine/supported-engine? :search.engine/appdb)
    (let [test-thread       (Thread/currentThread)
          orig-reindex!     search.engine/reindex!
          other-locale      (if (= "de" (system/site-locale)) "es_ES" "de")
          reindexes         (atom 0)
          worktree-requests (atom 0)]
      (with-redefs [search.engine/reindex! (fn [& args]
                                             (if (identical? test-thread (Thread/currentThread))
                                               (swap! reindexes inc)
                                               (apply orig-reindex! args)))]
        (mt/with-dynamic-fn-redefs [search.worktree/request-index-builds! (fn [& _] (swap! worktree-requests inc))]
          (binding [search.ingestion/*force-sync* true]
            (testing "disabled search updates skip locale-change reindexing"
              (binding [search.ingestion/*disable-updates* true]
                (mt/with-temporary-setting-values [site-locale other-locale]
                  (is (zero? @reindexes))))
              (is (zero? @reindexes))
              (is (zero? @worktree-requests)))
            (testing "same previous-value and new-value still reindex in case the local settings cache is stale"
              (events/publish-event! :event/setting-update
                                     {:details {:key :site-locale :previous-value "en" :new-value "en"}})
              (is (= 1 @reindexes))
              (is (= 1 @worktree-requests)))
            (testing "changed site-locale or events without previous-value still reindex"
              (events/publish-event! :event/setting-update
                                     {:details {:key :site-locale :previous-value "en" :new-value "de"}})
              (events/publish-event! :event/setting-update
                                     {:details {:key :site-locale}})
              (is (= 3 @reindexes))
              (is (= 3 @worktree-requests)))))))))

(deftest ^:synchronized locale-change-recovers-after-unstarted-task-test
  (when (search.engine/supported-engine? :search.engine/appdb)
    (let [^ExecutorService executor (#'search.appdb/new-locale-reindex-executor)
          orig-submit!              (mt/original-fn #'quick-task/submit-task-on!)
          orig-reindex!             search.engine/reindex!
          failed-start              (promise)
          ran?                      (promise)]
      (binding [search.spec/*testing-only-index-version-hash* (str (random-uuid))]
        (mc/with-bindings {@#'search.appdb/locale-reindex-executor-component executor}
          (with-redefs [search.engine/reindex!
                        (fn [& args]
                          (if (identical? executor @@#'search.appdb/locale-reindex-executor-component)
                            (deliver ran? true)
                            (apply orig-reindex! args)))]
            (mt/with-dynamic-fn-redefs [quick-task/submit-task-on!
                                        (fn [exec opts f]
                                          (if (and (identical? exec executor)
                                                   (not (realized? failed-start)))
                                            ;; Simulate a submitted task whose worker thread fails to start before `f` runs.
                                            (.submit ^ExecutorService exec
                                                     ^Callable (fn []
                                                                 (deliver failed-start true)
                                                                 (throw (OutOfMemoryError. "unable to create native thread"))))
                                            (orig-submit! exec opts f)))
                                        search.worktree/request-index-builds! (constantly nil)]
              (try
                (events/publish-event! :event/setting-update {:details {:key :site-locale}})
                (is (true? (deref failed-start 5000 ::timed-out)))
                (events/publish-event! :event/setting-update {:details {:key :site-locale}})
                (is (true? (deref ran? 5000 ::timed-out)))
                (.shutdown executor)
                (is (.awaitTermination executor 5 TimeUnit/SECONDS))
                (finally
                  (.shutdownNow executor)
                  (.awaitTermination executor 5 TimeUnit/SECONDS))))))))))

(deftest ^:synchronized locale-change-recovers-after-rejected-submission-test
  (when (search.engine/supported-engine? :search.engine/appdb)
    (let [shut-down                 (doto ^ExecutorService (#'search.appdb/new-locale-reindex-executor) (.shutdown))
          ^ExecutorService executor (#'search.appdb/new-locale-reindex-executor)
          orig-reindex!             search.engine/reindex!
          ran?                      (promise)]
      (binding [search.spec/*testing-only-index-version-hash* (str (random-uuid))]
        (testing "a rejected submission is logged"
          (mc/with-bindings {@#'search.appdb/locale-reindex-executor-component shut-down}
            (is (true? (mt/with-log-messages-for-level [messages [metabase.search.appdb.core :error]]
                         (events/publish-event! :event/setting-update {:details {:key :site-locale}})
                         (boolean (some #(re-find #"Failed to submit appdb search locale-change reindex"
                                                  (:message %))
                                        (messages))))))))
        (testing "a subsequent locale change still submits and runs after a rejected submission"
          (mc/with-bindings {@#'search.appdb/locale-reindex-executor-component executor}
            (with-redefs [search.engine/reindex!
                          (fn [& args]
                            (if (identical? executor @@#'search.appdb/locale-reindex-executor-component)
                              (deliver ran? true)
                              (apply orig-reindex! args)))]
              (mt/with-dynamic-fn-redefs [search.worktree/request-index-builds! (constantly nil)]
                (try
                  (events/publish-event! :event/setting-update {:details {:key :site-locale}})
                  (is (true? (deref ran? 5000 ::timed-out)))
                  (.shutdown executor)
                  (is (.awaitTermination executor 5 TimeUnit/SECONDS))
                  (finally
                    (.shutdownNow executor)
                    (.awaitTermination executor 5 TimeUnit/SECONDS)))))))))))

(deftest locale-change-in-a-worktree-reindexes-the-default-worktree-test
  (when (and config/ee-available? (contains? #{:mysql :postgres} (mdb/db-type)))
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "locale-change-test-branch"}]
      (let [reindexed-in-a-worktree? (promise)]
        (with-redefs [search.engine/reindex! (fn [& _]
                                               (deliver reindexed-in-a-worktree? (mdb/non-default-worktree?)))]
          ;; synchronous, since the transaction of `mt/with-temp` rolls back, which drops an after-commit reindex
          (binding [search.ingestion/*force-sync* true]
            (mdb/with-worktree-scope worktree-id
              (events/publish-event! :event/setting-update {:details {:key :site-locale}})))
          (is (false? (deref reindexed-in-a-worktree? 5000 ::timed-out))))))))

(deftest locale-change-rebuilds-the-index-in-the-new-language-test
  (when (= :postgres (mdb/db-type))
    (search.tu/with-temp-index-table
      (mt/with-temp [:model/Card _ {:name "Häuser"}]
        (search.engine/reindex! :search.engine/appdb {:in-place? true})
        (let [english-index (search.index/active-table)]
          (is (empty? (search.index/search "haus")))
          (mt/with-temporary-setting-values [site-locale "de"]
            (is (not= english-index (search.index/active-table)))
            (is (= [["card" "Häuser"]] (search.index/search "haus")))))))))

(deftest locale-change-discards-the-old-index-of-the-new-locale-test
  (when (search.engine/supported-engine? :search.engine/appdb)
    (binding [search.spec/*testing-only-index-version-hash* "locale-change-discard-test"
              search.ingestion/*force-sync*                 true]
      (mc/with-bindings {(search.index/indexes-handle) {}}
        (with-redefs [search.engine/reindex!                (constantly nil)
                      search.worktree/request-index-builds! (constantly nil)]
          (let [index-in       (fn [locale]
                                 (binding [i18n/*site-locale-override* locale]
                                   (search.index/current-active-table)))
                change-locale! (fn [previous-value new-value]
                                 (binding [i18n/*site-locale-override* new-value]
                                   (events/publish-event! :event/setting-update
                                                          {:details {:key            :site-locale
                                                                     :previous-value previous-value
                                                                     :new-value      new-value}})))]
            (try
              (doseq [locale ["en_ZZ" "eo"]]
                (binding [i18n/*site-locale-override* locale]
                  (search.index/sync-tracking-atoms!)
                  (search.index/reset-index!)))
              (testing "setting the same locale again keeps its index"
                (change-locale! "eo" "eo")
                (is (some? (index-in "eo"))))
              (testing "returning to a locale discards its index, which missed the writes made since"
                (change-locale! "eo" "en_ZZ")
                (is (=? {"en_ZZ" nil?, "eo" some?}
                        {"en_ZZ" (index-in "en_ZZ"), "eo" (index-in "eo")})))
              (finally
                (t2/delete! :model/SearchIndexMetadata :version (search.index/index-version))
                (search.index/delete-obsolete-tables!)))))))))

(deftest locale-change-ends-a-running-rebuild-of-the-new-locale-test
  (when (search.engine/supported-engine? :search.engine/appdb)
    (binding [search.spec/*testing-only-index-version-hash* "locale-change-lease-test"]
      (let [coordinate-in (fn [locale]
                            (binding [i18n/*site-locale-override* locale]
                              (search.lease/coordinates :search.engine/appdb)))
            claim         (search.lease/try-acquire! (coordinate-in "eo"))
            other-claim   (search.lease/try-acquire! (coordinate-in "en_ZZ"))]
        (try
          (binding [i18n/*site-locale-override* "eo"]
            (search.index/discard-locale-indexes!))
          (testing "the rebuild that another node was running in this locale has lost its lease"
            (is (false? (search.lease/renew! claim))))
          (testing "so a new rebuild can start at once"
            (is (=? {:acquired? true}
                    (search.lease/do-with-lease (coordinate-in "eo") (constantly nil) {:wait? false}))))
          (testing "a rebuild in another locale keeps its lease"
            (is (true? (search.lease/renew! other-claim))))
          (finally
            (run! search.lease/release! [claim other-claim])))))))

(deftest ^:synchronized locale-change-reindexes-under-the-lease-test
  (when (search.engine/supported-engine? :search.engine/appdb)
    (binding [search.spec/*testing-only-index-version-hash* (str (random-uuid))]
      (let [test-thread       (Thread/currentThread)
            orig-reindex!     search.engine/reindex!
            orig-try-acquire! (mt/original-fn #'search.lease/try-acquire!)
            started           "Reindexing appdb index because the site locale changed."
            reindexes         (atom [])
            attempts          (atom 0)
            change-locale!    (fn []
                                (reset! reindexes [])
                                (reset! attempts 0)
                                (mt/with-log-messages-for-level [messages [metabase.search.appdb.core :info]]
                                  ;; an unchanged locale, since a new one discards the leases of its rebuilds
                                  (events/publish-event! :event/setting-update
                                                         {:details {:key            :site-locale
                                                                    :previous-value "en"
                                                                    :new-value      "en"}})
                                  {:reindexes @reindexes
                                   :attempts  @attempts
                                   :messages  (map :message (messages))}))]
        (with-redefs [search.engine/reindex! (fn [& args]
                                               (if (identical? test-thread (Thread/currentThread))
                                                 (swap! reindexes conj {:leased? (search.lease/leased?)})
                                                 (apply orig-reindex! args)))]
          (mt/with-dynamic-fn-redefs [quick-task/submit-task-on!            (fn [_executor _opts f] (f))
                                      search.worktree/request-index-builds! (constantly nil)
                                      search.lease/try-acquire!             (fn [& args]
                                                                              (swap! attempts inc)
                                                                              (apply orig-try-acquire! args))]
            (testing "a free lease is held for the reindex"
              (is (= {:reindexes [{:leased? true}], :attempts 1, :messages [started]}
                     (change-locale!))))
            (testing "a forced-synchronous reindex takes no lease"
              (search.tu/with-sync-search-indexing
                (is (= {:reindexes [{:leased? false}], :attempts 0, :messages [started]}
                       (change-locale!)))))
            (testing "while another rebuild holds the lease, the reindex is skipped after one attempt"
              (let [claim (orig-try-acquire! (search.lease/coordinates :search.engine/appdb))]
                (try
                  (is (= {:reindexes []
                          :attempts  1
                          :messages  [started
                                      (str "Skipping appdb search locale-change reindex; "
                                           "a rebuild is already running")]}
                         (change-locale!)))
                  (finally
                    (search.lease/release! claim)))))))))))

(defn- timing-search-context []
  (search.impl/search-context {:current-user-id             (mt/user->id :crowberto)
                               :is-superuser?               true
                               :is-impersonated-user?       false
                               :is-sandboxed-user?          false
                               :is-routed-user?             false
                               :models                     #{"card"}
                               :search-string              "ibis"
                               :search-engine              "appdb"
                               :calculate-available-models? true
                               :limit-int                  2}))

(deftest results-wait-for-pending-index-updates-test
  (search.tu/with-temp-index-table
    (let [search-blocking (fn [block? finished?]
                            (let [timeouts (atom [])]
                              (mt/with-temp-env-var-value! [mb-experimental-search-block-on-queue block?]
                                (mt/with-dynamic-fn-redefs [search.ingestion/await-pending-updates! (fn [timeout-ms]
                                                                                                      (swap! timeouts conj timeout-ms)
                                                                                                      finished?)]
                                  (mt/with-log-messages-for-level [messages [metabase.search.appdb.core :warn]]
                                    (let [results (vec (search.tu/search-results "orders" {:search-engine "appdb"}))]
                                      {:results  results
                                       :timeouts @timeouts
                                       :warnings (map :message (messages))}))))))]
      (testing "with the env var on, a search first waits up to two seconds for pending index updates"
        (is (= {:results [], :timeouts [2000], :warnings []}
               (search-blocking true true))))
      (testing "when the updates do not finish in time, the search logs a warning and still returns"
        (is (= {:results  []
                :timeouts [2000]
                :warnings ["Returning search results before pending index updates finished."]}
               (search-blocking true false))))
      (testing "with the env var off, a search does not wait"
        (is (= {:results [], :timeouts [], :warnings []}
               (search-blocking false false)))))))

(deftest results-in-a-worktree-match-the-search-test
  (when config/ee-available?
    (search.tu/with-temp-index-table
      (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "results-test-branch"}
                     :model/Card               {card-id :id}     {:name "ibis one"}
                     :model/Card               _                 {:name "heron one"}]
        (search.engine/reindex! :search.engine/appdb {:in-place? true})
        (let [ctx   (timing-search-context)
              table (search.index/active-table)]
          ;; One table stands in for both indexes. Cards come only from the worktree's.
          (mc/with-bindings {(search.index/indexes-handle) {mdb/default-worktree-id {:active table}
                                                            worktree-id             {:active table}}}
            (mdb/with-worktree-scope worktree-id
              (is (= [["card" card-id]]
                     (map (juxt :model :id) (search.engine/results ctx)))))))))))

(defn- result-scores
  "A map from the ID of each of `results` to its `[score weight]` pairs, for the scorers `scorer-names`."
  [results scorer-names]
  (into {}
        (map (fn [{:keys [id all-scores]}]
               [id (into {}
                         (keep (fn [{:keys [name score weight]}]
                                 (when (contains? scorer-names name)
                                   [name [(double score) weight]])))
                         all-scores)]))
        results))

(deftest results-explain-their-scores-test
  (search.tu/with-temp-index-table
    (search.tu/index-labelled-documents! {1 {:name "ibis one", :view_count 10, :creator_id (mt/user->id :crowberto)}
                                          2 {:name "ibis two", :view_count 5, :creator_id (mt/user->id :rasta)}
                                          3 {:name "heron one"}}
                                         identity)
    (let [ctx (assoc (timing-search-context) :weights {:view-count 7, :mine 3})]
      (testing "each match has its scores, for its views against its model's percentile and for its creator, with the search's weights"
        ;; a fixed percentile, since H2 only approximates it
        (mt/with-dynamic-fn-redefs [search.db/view-count-percentile-rows (constantly [{:model "card", :vcp 10}])]
          (is (= {1 {:view-count [1.0 7], :mine [1.0 3]}
                  2 {:view-count [0.5 7], :mine [0.0 3]}}
                 (result-scores (search.engine/results ctx) #{:view-count :mine})))))
      (testing "a search that returns no results, only their count, does not read the view count percentiles"
        (mt/with-dynamic-fn-redefs [search.db/view-count-percentile-rows
                                    (fn [& _] (throw (ex-info "Unnecessary percentile read" {})))]
          (is (= #{1 2}
                 (into #{} (map :id) (search.engine/results (assoc ctx :limit-int 0))))))))))

(deftest results-in-a-worktree-score-views-against-the-default-worktree-test
  (when config/ee-available?
    (search.tu/with-temp-index-table
      (let [main-table     (search.index/active-table)
            worktree-table (search.index/gen-table-name "_temp")]
        (search.index/create-table! worktree-table)
        (try
          (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "view-score-test-branch"}]
            (let [ctx (timing-search-context)]
              (search.tu/index-labelled-documents! {1 {:name "ibis main"}} identity)
              (mc/with-bindings {(search.index/indexes-handle) {mdb/default-worktree-id {:active main-table}
                                                                worktree-id             {:active worktree-table}}}
                (mdb/with-worktree-scope worktree-id
                  (search.tu/index-labelled-documents! {2 {:name "ibis worktree", :view_count 5}} identity)
                  (testing "the worktree's card scores against main's percentile, and main's own card is left out"
                    ;; fixed percentiles, since H2 only approximates them
                    (mt/with-dynamic-fn-redefs [search.db/view-count-percentile-rows
                                                (fn [table _p-value]
                                                  [{:model "card", :vcp (if (= main-table table) 10 5)}])]
                      (is (= {2 {:view-count [0.5 2]}}
                             (result-scores (search.engine/results ctx) #{:view-count})))))))))
          (finally
            (search.lease/do-with-ddl-connection
             #(search.db/drop-search-index-table-if-exists! % worktree-table))))))))

(deftest missing-active-table-test
  (when (search.engine/supported-engine? :search.engine/appdb)
    (binding [search.spec/*testing-only-index-version-hash* "missing-active-table-test"]
      (mc/with-bindings {(search.index/indexes-handle) {}}
        (try
          (search.index/reset-index!)
          (let [ctx (assoc (timing-search-context) :search-string nil)]
            (search.lease/do-with-ddl-connection
             #(search.db/drop-search-index-table! % (search.index/current-active-table)))
            (testing "when the metadata names a table that is gone, the index has no models"
              (is (= #{} (search.engine/model-set ctx))))
            (testing "a diagnosis says that there is no index"
              (is (= {:type :missing-from-index, :details {:reason :no-active-index}}
                     (search.engine/diagnose ctx "card" 1)))))
          (finally
            (t2/delete! :model/SearchIndexMetadata :version (search.index/index-version))
            (search.index/delete-obsolete-tables!)))))))

(deftest diagnose-test
  (search.tu/with-temp-index-table
    (mt/with-temp [:model/Collection {coll-id :id :as coll} {}
                   :model/Card       {card-id :id}          {:name "ibis one"}
                   :model/Card       {metric-id :id}        {:name "ibis metric", :type :metric, :collection_id coll-id}]
      (search.engine/reindex! :search.engine/appdb {:in-place? true})
      (let [ctx           (timing-search-context)
            diagnose-card (fn [overrides]
                            (search.engine/diagnose (merge ctx overrides) "card" card-id))]
        (testing "a row that matches the search is a candidate"
          (is (= {:type :candidate, :details {:search-string "ibis"}}
                 (diagnose-card {}))))
        (testing "a search without text matches every row that the filters admit"
          (is (= {:type :candidate, :details {:search-string nil}}
                 (diagnose-card {:search-string nil}))))
        (testing "a row whose text does not match says what was searched"
          (is (= {:type :not-matching, :details {:search-string "heron", :search-native-query false}}
                 (diagnose-card {:search-string "heron"})))
          (is (= {:type :not-matching, :details {:search-string "heron", :search-native-query true}}
                 (diagnose-card {:search-string "heron", :search-native-query true}))))
        (testing "a filtered row names the filter that excludes it"
          (is (= {:type :filtered, :details {:excluded-by :models}}
                 (diagnose-card {:models #{"dashboard"}}))))
        (testing "a row that the user cannot read is excluded by permissions"
          (mt/with-non-admin-groups-no-collection-perms coll
            (mt/with-test-user :rasta
              (is (= {:type :filtered, :details {:excluded-by :permissions}}
                     (search.engine/diagnose (assoc ctx
                                                    :current-user-id (mt/user->id :rasta)
                                                    :is-superuser?   false
                                                    :models          #{"metric"})
                                             "metric" metric-id))))))
        (testing "a row that the index lacks names the index"
          (let [table (search.index/active-table)]
            (t2/delete! table :model "card" :model_id (str card-id))
            (is (= {:type :missing-from-index, :details {:active-table table}}
                   (diagnose-card {})))))))))

(deftest diagnose-in-a-worktree-test
  (when config/ee-available?
    (search.tu/with-temp-index-table
      (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id}  {:branch "diagnose-test-branch"}
                     :model/Database           {db-id :id}        {}
                     :model/Table              {shared-table :id} {:db_id db-id}
                     :model/Table              {own-table :id}    {:db_id db-id}
                     :model/Card               {card-id :id}      {}]
        (search.engine/reindex! :search.engine/appdb {:in-place? true})
        ;; built outside the worktree, where building a search context fails without an index
        (let [ctx      (assoc (timing-search-context) :search-string nil)
              diagnose (fn [model id]
                         (search.engine/diagnose (assoc ctx :models #{model}) model id))]
          (mdb/with-worktree-scope worktree-id
            (mt/with-temp [:model/TableUserSettings _ {:table_id own-table}]
              (testing "documents that every worktree shares are looked up in the default worktree's index"
                (is (=? {:type :candidate} (diagnose "database" db-id)))
                (is (=? {:type :candidate} (diagnose "table" shared-table))))
              (testing "the worktree's own documents are looked up in its own index, which does not exist here"
                (let [no-index {:type :missing-from-index, :details {:reason :no-active-index}}]
                  (is (= no-index (diagnose "table" own-table)))
                  (is (= no-index (diagnose "card" card-id))))))))))))

(deftest indexed-keyword-table-permission-grant-sets-test
  (let [ctx        (assoc (timing-search-context) :is-superuser? false :models #{"table"})
        column     [:cast :search_index.model_id :integer]
        grant-set? (fn [ctx]
                     (let [clause (search.permissions/permitted-tables-clause ctx column)]
                       (boolean (some #(and (vector? %)
                                            (= [:in :mt.id] (take 2 %))
                                            (= [:dp.table_id] (:select (nth % 2 nil))))
                                      (tree-seq coll? seq clause)))))]
    (testing "PostgreSQL indexed keyword search uses grant sets"
      (is (= (= :postgres (mdb/db-type)) (grant-set? ctx))))
    (testing "other paths keep their existing permission clauses"
      (is (false? (grant-set? (assoc ctx :search-string nil))))
      (is (false? (grant-set? (assoc ctx :search-engine :search.engine/in-place))))
      (is (false? (grant-set? (assoc ctx :is-superuser? true)))))))

(deftest search-stage-timings-test
  (search.tu/with-temp-index-table
    (mt/with-model-cleanup [:model/Card]
      (mt/with-current-user (mt/user->id :crowberto)
        (card/create-cards! (for [bird-name ["ibis one" "ibis two" "ibis three" "ibis four"]]
                              {:name                   bird-name
                               :creator_id             (mt/user->id :crowberto)
                               :database_id            (mt/id)
                               :display                :table
                               :visualization_settings {}
                               :dataset_query          (lib/native-query (mt/metadata-provider) "SELECT 1")}))
        (tracing.tu/with-span-exporter [exporter]
          (mt/with-dynamic-fn-redefs [tracing/group-enabled? #(= % :search)]
            (is (= 2 (count (:data (search.impl/search (timing-search-context))))))
            (is (=? {"search.query"       {:search.engine "appdb", :search.row_count 4, :search.outcome "success"}
                     "search.rank"        {:search.row_count 4, :search.outcome "success"}
                     "search.page"        {:search.row_count 2, :search.outcome "success"}
                     "search.execute"     {:search.row_count 2, :search.outcome "success"}
                     "search.appdb.query" {:search.query_length 4}}
                    (into {} (map (fn [{:keys [name attrs]}] [name (update-keys attrs keyword)]))
                          (tracing.tu/finished-spans exporter))))))))))

(deftest failed-query-timing-test
  (search.tu/with-temp-index-table
    (mt/with-current-user (mt/user->id :crowberto)
      (let [failure (ex-info "query failed" {})]
        (tracing.tu/with-span-exporter [exporter]
          (mt/with-dynamic-fn-redefs [tracing/group-enabled? #(= % :search)
                                      search.db/scored-search-rows (fn [& _] (throw failure))]
            (is (identical? failure (try (search.impl/search (timing-search-context))
                                         (catch Exception e e))))
            (is (= {"search.query" "error", "search.rank" "error", "search.execute" "error"}
                   (into {} (keep (fn [{:keys [name attrs]}]
                                    (when-let [outcome (get attrs "search.outcome")]
                                      [name outcome])))
                         (tracing.tu/finished-spans exporter))))))))))

(deftest rebuilds-in-a-worktree-index-main-rows-test
  (when config/ee-available?
    (search.tu/with-temp-index-table
      (let [term "Worktree rebuild test card"]
        (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id}  {:branch "rebuild-test-branch"}
                       :model/Card               {main-card-id :id} {:name term}]
          (let [indexed-cards (fn []
                                (mdb/with-default-worktree-scope
                                  (t2/select-fn-set :model_id (search.index/active-table)
                                                    :model "card"
                                                    :name  term)))]
            (mdb/with-worktree-scope worktree-id
              (mt/with-temp [:model/Card _ {:name term}]
                (testing "a reindex started in a worktree indexes the rows of the default worktree"
                  @(search/reindex!)
                  (is (= #{(str main-card-id)} (indexed-cards))))
                (testing "a forced reset started in a worktree indexes the rows of the default worktree"
                  (search/init-index! {:force-reset? true})
                  (is (= #{(str main-card-id)} (indexed-cards))))))))))))
