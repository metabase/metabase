(ns metabase.testing-api.api-test
  (:require
   [clojure.java.io :as io]
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer :all]
   [honey.sql :as sql]
   [java-time.api :as t]
   [java-time.clock]
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.global-system.mutable-component :as mc]
   [metabase.llm.settings :as llm.settings]
   [metabase.metabot.config :as metabot.config]
   [metabase.metabot.tools.search :as metabot.search]
   [metabase.premium-features.core :as premium-features]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.core :as search]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.test-util :as search.tu]
   [metabase.server.settings :as server.settings]
   [metabase.session.api :as session.api]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]
   [metabase.testing-api.api :as testing]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.queue :as queue]
   [metabase.util.throttle :as u.throttle])
  (:import
   (com.mchange.v2.c3p0 DataSources)
   (javax.sql DataSource)
   (org.h2.jdbcx JdbcDataSource)))

(set! *warn-on-reflection* true)

(deftest snapshot-test
  (when (= (mdb/db-type) :h2)
    (let [snapshot-name (mt/random-name)]
      (testing "Just make sure the snapshot endpoint doesn't crash."
        (let [file (io/file (#'testing/snapshot-path-for-name snapshot-name))]
          (try
            (is (= nil
                   (mt/user-http-request :rasta :post 204 (format "testing/snapshot/%s" snapshot-name))))
            (testing (format "File %s should have been created" (str file))
              (is (.exists file)))
            (finally
              (.delete file))))))))

(deftest restore-test
  (when (= (mdb/db-type) :h2)
    (let [path (format "testing/restore/%s" (mt/random-name))]
      (testing "Should throw Exception if file does not exist"
        (is (= "Not found."
               (mt/user-http-request :rasta :post 404 path))))
      (testing "An indexing timeout prevents reaching the missing snapshot"
        (mt/with-dynamic-fn-redefs [search.ingestion/await-pending-updates! (constantly false)]
          (is (=? {:message "Timed out waiting for search indexing before restoring a snapshot."}
                  (mt/user-http-request :rasta :post 500 path))))))))

(deftest restore-waits-for-in-flight-indexing-test
  (mt/initialize-if-needed! :db :test-users :web-server)
  (let [test-queue    (queue/delay-queue)
        pending       (atom 2)
        queue-cleared (promise)
        restored      (promise)]
    (queue/put-with-delay! test-queue 60000 ["card" [:= :this.id 1]])
    (add-watch pending ::queue-cleared
               (fn [_key _ref _old new]
                 (when (= new 1)
                   (deliver queue-cleared true))))
    (with-redefs [search.ingestion/queue           test-queue
                  search.ingestion/pending-updates pending]
      (mt/with-dynamic-fn-redefs [testing/restore-snapshot!     (fn [_name] (deliver restored @pending))
                                  search/sync-from-restored-db! (constantly nil)]
        (let [request (future (mt/user-http-request :rasta :post 204 "testing/restore/in-flight-indexing"))]
          (try
            (is (true? (deref queue-cleared 2000 ::timeout)))
            (is (empty? test-queue))
            (is (= ::waiting (deref restored 100 ::waiting))
                "Restoration cannot start while the remaining batch is still being indexed")
            (reset! pending 0)
            (is (nil? (deref request 2000 ::timeout)))
            (is (= 0 (deref restored 2000 ::timeout)))
            (finally
              (reset! pending 0)
              (future-cancel request))))))))

(deftest e2e-test
  (when (= (mdb/db-type) :h2)
    (testing "Should be able to snapshot & restore stuff"
      (let [snapshot-name (munge (u/qualified-name ::test-snapshot))]
        (try
          (is (= nil
                 (mt/user-http-request :rasta :post 204 (format "testing/snapshot/%s" snapshot-name))))
          (is (= nil
                 (mt/user-http-request :rasta :post 204 (format "testing/restore/%s" snapshot-name))))
          (finally
            (.delete (io/file (#'testing/snapshot-path-for-name snapshot-name))))))))
  (when (= (mdb/db-type) :h2)
    (testing "Restore should reset the java-time clock"
      (let [snapshot-name (munge (u/qualified-name ::test-snapshot))]
        (try
          (mt/user-http-request :rasta :post 204 (format "testing/snapshot/%s" snapshot-name))
          ;; Set the clock to a fixed time
          (mt/user-http-request :rasta :post 200 "testing/set-time" {:time "2024-01-01T00:00:00Z"})
          (is (some? java-time.clock/*clock*) "Clock should be set before restore")
          ;; Restore should reset the clock
          (mt/user-http-request :rasta :post 204 (format "testing/restore/%s" snapshot-name))
          (is (nil? java-time.clock/*clock*) "Clock should be reset after restore")
          (finally
            (alter-var-root #'java-time.clock/*clock* (constantly nil))
            (.delete (io/file (#'testing/snapshot-path-for-name snapshot-name)))))))))

(deftest restore-passes-optional-premium-embedding-token-test
  (let [synced-tokens (atom [])
        token         (apply str (repeat 64 "a"))]
    (mt/with-dynamic-fn-redefs [testing/restore-snapshot!             (constantly :ok)
                                search/sync-from-restored-db!         (constantly nil)
                                premium-features/sync-restored-token! (fn [t] (swap! synced-tokens conj t))]
      (is (nil? (mt/user-http-request :rasta :post 204 "testing/restore/default")))
      (is (nil? (mt/user-http-request :rasta :post 204 "testing/restore/embedding-sdk"
                                      {:premium_embedding_token token})))
      (is (= [nil token] @synced-tokens)))))

(deftest restore-refreshes-search-index-test
  (when (and (= (mdb/db-type) :h2) (search/supports-index?))
    (testing "After restore, the search index tracking atoms should reflect the restored state"
      (let [snapshot-name (munge (u/qualified-name ::search-index-snapshot))]
        (try
          ;; Ensure a search index exists before snapshotting
          (mt/user-http-request :crowberto :post 200 "search/re-init")
          (is (some? (search.index/active-table))
              "Precondition: search index should exist before snapshot")
          ;; Snapshot with a valid search index in place
          (mt/user-http-request :rasta :post 204 (format "testing/snapshot/%s" snapshot-name))
          ;; Clear the tracking atoms so we can verify they get restored
          ;; keeps the time of the next sync, so the read below does not sync the tables back
          (mc/swap! (search.index/indexes-handle) update mdb/default-worktree-id assoc :active nil, :pending nil)
          (is (nil? (search.index/active-table))
              "Precondition: tracking atoms should be cleared before restore")
          ;; Restore should call sync-from-restored-db! and refresh the atoms
          (mt/user-http-request :rasta :post 204 (format "testing/restore/%s" snapshot-name))
          (is (some? (search.index/active-table))
              "After restore, the active search index table should be tracked")
          (finally
            (.delete (io/file (#'testing/snapshot-path-for-name snapshot-name)))))))))

(deftest snapshot-restore-works-with-views
  ;; workaround for https://github.com/h2database/h2database/issues/3942, see comment in
  ;; `restore-app-db-from-snapshot!` for more details
  (let [snapshot-name (str (random-uuid))]
    (mt/with-temp-empty-app-db [_conn :h2]
      (jdbc/execute! {:datasource (mdb/app-db)} ["create table test_table (a int)"])
      (jdbc/execute! {:datasource (mdb/app-db)} (sql/format {:insert-into :test_table :columns [:a] :values [[1]]} {:quoted false}))
      (jdbc/execute! {:datasource (mdb/app-db)} ["create or replace view test_view as select a from test_table"])
      (jdbc/execute! {:datasource (mdb/app-db)} ["alter table test_table add column b int"])
      (#'testing/save-snapshot! snapshot-name))
    (mt/with-temp-empty-app-db [_conn :h2]
      (#'testing/restore-snapshot! snapshot-name)
      (is (= [{:a 1}] (jdbc/query {:datasource (mdb/app-db)} (sql/format {:select [:a] :from [:test_view]} {:quoted false})))))))

(deftest set-time-test
  (try
    (let [t (t/zoned-date-time 2024 7 8 15 00 00)]
      (testing "You can set exact date and reset it back"
        (is (= {:result "set" :time "2024-07-08T15:00:00.000Z"}
               (mt/user-http-request :rasta :post 200 "testing/set-time"
                                     {:time (u.date/format t)})))
        (is (=? {:result "reset" :time string?}
                (mt/user-http-request :rasta :post 200 "testing/set-time"))))
      (testing "You can move date with `add-ms`"
        (is (= {:result "set" :time "2024-07-08T15:00:00.000Z"}
               (mt/user-http-request :rasta :post 200 "testing/set-time"
                                     {:time (u.date/format t)})))
        (is (= {:result "set" :time "2024-07-08T15:00:10.000Z"}
               (mt/user-http-request :rasta :post 200 "testing/set-time" {:add-ms 10000})))
        (is (=? {:result "reset" :time string?}
                (mt/user-http-request :rasta :post 200 "testing/set-time")))))
    (finally
      (alter-var-root #'java-time.clock/*clock* (constantly nil)))))

(deftest reset-throttlers-test
  (let [throttler (:username @#'session.api/login-throttlers)]
    (try
      (reset! (:attempts throttler) (list ["someone@metabase.test" (u.throttle/now-ms)]))
      (testing "POST /api/testing/reset-throttlers clears accumulated throttle state"
        (is (= {:success true}
               (mt/user-http-request :rasta :post 200 "testing/reset-throttlers")))
        (is (empty? @(:attempts throttler))))
      (finally
        (reset! (:attempts throttler) nil)))))

(deftest replace-llm-providers-test
  (mt/with-temporary-setting-values [llm.settings/llm-providers []]
    (let [connections [{:key    "anthropic"
                        :type   "anthropic"
                        :name   "Anthropic"
                        :config {:api-key "sk-ant-test-key"}}]]
      (is (nil? (mt/user-http-request :rasta :put 204 "testing/llm-providers" {:value connections})))
      (is (= connections (vec (llm.settings/llm-providers))))
      (testing "unknown connection fields cannot reach storage"
        (is (nil? (mt/user-http-request :rasta :put 204 "testing/llm-providers"
                                        {:value [(assoc (first connections) :unknown "value")]})))
        (is (= connections (vec (llm.settings/llm-providers)))))
      (testing "unknown provider config fields are rejected"
        (is (some? (mt/user-http-request :rasta :put 400 "testing/llm-providers"
                                         {:value [(update (first connections) :config assoc :unknown "value")]})))
        (is (= connections (vec (llm.settings/llm-providers)))))
      (testing "provider-internal stored config fields are accepted"
        (mt/with-temp-env-var-value! [mb-llm-allowed-networks "allow-all"]
          (let [vllm [{:key    "vllm"
                       :type   "vllm"
                       :name   "vLLM"
                       :config {:base-url       "http://localhost:8000/v1"
                                :model-reasoning "true"}}]]
            (is (nil? (mt/user-http-request :rasta :put 204 "testing/llm-providers" {:value vllm})))
            (is (= vllm (vec (llm.settings/llm-providers))))))))))

(deftest set-isolated-origin-test
  (mt/with-temporary-setting-values [site-url        "http://localhost:4000"
                                     isolated-origin nil]
    (is (nil? (mt/user-http-request :rasta :put 204 "testing/isolated-origin" {:value "http://127.0.0.1:4000"})))
    (is (= "http://127.0.0.1:4000" (server.settings/isolated-origin)))
    (testing "a nil value unsets it"
      (is (nil? (mt/user-http-request :rasta :put 204 "testing/isolated-origin" {:value nil})))
      (is (nil? (server.settings/isolated-origin))))))

(deftest ^:parallel metabot-retrieve-is-for-admins-test
  (is (= "You don't have permissions to do that."
         (mt/user-http-request :rasta :post 403 "testing/metabot/retrieve"
                               {:retriever "general", :arguments {:keyword_queries ["orders"]}}))))

(deftest metabot-retrieve-debug-test
  (search.tu/with-legacy-search
    (let [body   {:retriever "general", :arguments {:keyword_queries [(str (random-uuid))]}}
          replay #(mt/user-http-request :crowberto :post 200 "testing/metabot/retrieve" %)]
      (doseq [[rule k] [[:cutoff nil] [:floor 12]]]
        (mt/with-temporary-setting-values [metabot-search-vector-selection rule
                                           metabot-search-vector-k         12]
          (let [plain (replay body)]
            (is (= #{:output} (set (keys plain))))
            (is (= (assoc plain :debug {:engines          ["in-place"]
                                        :vector_selection (name rule)
                                        :vector_k         k
                                        :candidates       0
                                        :close_candidates 0
                                        :page_candidates  0
                                        :visible          0
                                        :beyond_page      0})
                   (replay (assoc body :debug true))))))))))

(deftest metabot-retrieve-context-test
  (let [seen (atom [])
        body {:retriever   "nlq"
              :arguments   {:keyword_queries ["orders"]}
              :for_user_id (mt/user->id :rasta)
              :metabot_id  metabot.config/embedded-metabot-id}]
    (mt/with-dynamic-fn-redefs [metabot.search/search (fn [{:keys [profile-id metabot]}]
                                                        (swap! seen conj [api/*current-user-id* api/*is-superuser?*
                                                                          profile-id (:entity_id metabot)])
                                                        [])]
      (mt/user-http-request :crowberto :post 200 "testing/metabot/retrieve" body)
      (mt/user-http-request :rasta :post 403 "testing/metabot/retrieve"
                            (assoc body :debug true :for_user_id (mt/user->id :crowberto)))
      (mt/user-http-request :crowberto :post 404 "testing/metabot/retrieve" (assoc body :for_user_id Integer/MAX_VALUE))
      (mt/user-http-request :crowberto :post 400 "testing/metabot/retrieve" (assoc body :metabot_id "missing-metabot"))
      (mt/user-http-request :crowberto :post 400 "testing/metabot/retrieve" (assoc body :debug true :retriever "library"))
      (is (= [[(mt/user->id :rasta) false "nlq" metabot.config/embedded-metabot-id]] @seen)))))

(deftest metabot-retrieve-runs-the-named-tool-test
  (doseq [[retriever types arguments] [["general"
                                        ["dashboard" "document" "measure" "metric" "model" "question" "segment" "table"]
                                        {:keyword_queries ["orders"]}]
                                       ["nlq"
                                        ["metric" "measure" "segment" "model" "question" "table"]
                                        {:keyword_queries ["orders"]}]
                                       ["sql"
                                        ["model" "table"]
                                        {:keyword_queries ["orders"], :database_id (mt/id)}]]]
    (testing retriever
      (let [opts (atom nil)]
        (mt/with-dynamic-fn-redefs [metabot.search/search (fn [search-opts] (reset! opts search-opts) [])]
          (is (string? (:output (mt/user-http-request :crowberto :post 200 "testing/metabot/retrieve"
                                                      {:retriever retriever, :arguments arguments})))))
        (is (= types (vec (:entity-types @opts))))
        (is (= ["orders"] (:term-queries @opts)))))))

(deftest metabot-retrieve-rejects-bad-arguments-test
  (testing "an unknown retriever is rejected by the route's schema"
    (is (some? (:errors (mt/user-http-request :crowberto :post 400 "testing/metabot/retrieve"
                                              {:retriever "run_sql", :arguments {}})))))
  (testing "arguments the tool rejects are the caller's mistake"
    (doseq [[retriever arguments] [["sql"     {:keyword_queries ["orders"]}]
                                   ["general" {:keyword_queries ["orders"], :entity_typo ["table"]}]]]
      (is (=? {:error-class "validation"}
              (mt/user-http-request :crowberto :post 400 "testing/metabot/retrieve"
                                    {:retriever retriever, :arguments arguments})))))
  (testing "arguments that pass the tool's schema but name nothing to search are the caller's mistake too"
    (doseq [[retriever arguments code] [["general" {:keyword_queries [" "]}
                                         "metabase.metabot.tools.search/missing-query"]
                                        ["library" {:user_search_prompt " "}
                                         "metabase.metabot.tools.entity-retrieval/blank-search-prompt"]
                                        ["sql"     {:keyword_queries ["orders"], :database_id Integer/MAX_VALUE}
                                         "metabase.metabot.tools.search/unavailable-database"]]]
      (is (=? {:error-code code, :error-class "recoverable"}
              (mt/user-http-request :crowberto :post 400 "testing/metabot/retrieve"
                                    {:retriever retriever, :arguments arguments}))))))

(deftest metabot-retrieve-passes-arguments-through-test
  (testing "a null the tool accepts reaches the tool"
    (mt/with-dynamic-fn-redefs [metabot.search/search (constantly [])]
      (is (string? (:output (mt/user-http-request :crowberto :post 200 "testing/metabot/retrieve"
                                                  {:retriever "general"
                                                   :arguments {:keyword_queries ["orders"], :limit nil}})))))))

(deftest metabot-retrieve-reports-a-failed-call-test
  (mt/with-premium-features #{}
    (is (=? {:error-code  "metabase.metabot.tools.entity-retrieval/library-search-unavailable"
             :error-class "recoverable"}
            (mt/user-http-request :crowberto :post 502 "testing/metabot/retrieve"
                                  {:retriever "library"
                                   :arguments {:user_search_prompt "Where are the orders?"}})))))

(deftest metabot-retrieve-reports-failed-queries-test
  (testing "a search that lost some of its queries is a failure, not a smaller result"
    (let [debug    {:engines          ["appdb"]
                    :candidates       2
                    :close_candidates 1
                    :page_candidates  1
                    :visible          0
                    :beyond_page      1
                    :vector_selection :cutoff
                    :vector_k         nil}
          metadata {:failed-queries ["people"], :total 2, :strong-total 1}
          body     {:retriever "general", :arguments {:keyword_queries ["orders" "people"], :limit 1}}]
      (mt/with-dynamic-fn-redefs [metabot.search/search (fn [{:keys [debug?]}]
                                                          (with-meta [] (cond-> metadata debug? (assoc :search-debug debug))))]
        (let [plain (mt/user-http-request :crowberto :post 502 "testing/metabot/retrieve" body)
              debug (mt/user-http-request :crowberto :post 502 "testing/metabot/retrieve" (assoc body :debug true))]
          (is (= ["people"] (:failed-queries plain) (:failed-queries debug)))
          (is (re-find #"Showing 0 of 2 retrieved candidates" (:output plain)))
          (is (= (:output plain) (:output debug)))
          (is (not (contains? plain :debug)))
          (is (=? {:candidates 2, :close_candidates 1, :page_candidates 1, :visible 0, :beyond_page 1}
                  (:debug debug))))))))

(deftest reset-app-db-connection-pool-resets-quartz-pool-test
  (testing "resetting pools during snapshot restore closes open Quartz connections holding H2 locks"
    (let [raw-ds (doto (JdbcDataSource.)
                   (.setURL (format "jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1" (mt/random-name))))
          app-db (mdb/application-db :h2 raw-ds :create-pool? true)]
      (try
        (mdb/with-application-db app-db
          (jdbc/execute! {:datasource app-db} ["CREATE TABLE qrtz_lock_probe (id INT PRIMARY KEY)"])
          (jdbc/execute! {:datasource app-db} ["INSERT INTO qrtz_lock_probe (id) VALUES (1)"])
          ;; Hold an uncommitted H2 row lock via the dedicated Quartz pool.
          (let [qconn (.getConnection (mdb/quartz-data-source))]
            (try
              (.setAutoCommit qconn false)
              (jdbc/query {:connection qconn} ["SELECT * FROM qrtz_lock_probe FOR UPDATE"])
              (#'testing/reset-app-db-connection-pool!)
              ;; Resetting the Quartz pool destroys the underlying H2 connection and releases its lock.
              (with-open [conn (.getConnection ^DataSource app-db)]
                (jdbc/execute! {:connection conn} ["SET LOCK_TIMEOUT 1000"])
                (is (= [1] (jdbc/execute! {:connection conn} ["UPDATE qrtz_lock_probe SET id = 2 WHERE id = 1"]))))
              (is (thrown-with-msg? java.sql.SQLException #"closed"
                                    (jdbc/query {:connection qconn} ["SELECT 1"])))
              (finally
                (try (.close qconn) (catch Throwable _))))))
        (finally
          (DataSources/destroy ^DataSource (:data-source app-db))
          (DataSources/destroy ^DataSource (:quartz-data-source app-db)))))))

(deftest metabot-search-config-test
  (testing "Only an admin can inspect the effective search configuration"
    (is (= "You don't have permissions to do that."
           (mt/user-http-request :rasta :get 403 "testing/metabot/search-config"))))
  (doseq [[settings expected] [[{} {:vector_selection "cutoff", :vector_k nil}]
                               [{:metabot-search-vector-selection :cutoff
                                 :metabot-search-vector-k         20}
                                {:vector_selection "cutoff", :vector_k nil}]
                               [{:metabot-search-vector-selection :floor
                                 :metabot-search-vector-k         10}
                                {:vector_selection "floor", :vector_k 10}]
                               [{:metabot-search-vector-selection :floor
                                 :metabot-search-vector-k         20}
                                {:vector_selection "floor", :vector_k 20}]]]
    (testing (str "Capture the getter values " settings)
      (let [get-setting (mt/original-fn #'setting/get)
            registered? (mt/original-fn #'setting/registered?)]
        (mt/with-dynamic-fn-redefs [setting/registered? (fn [key]
                                                          (if (#{:metabot-search-vector-selection :metabot-search-vector-k} key)
                                                            (contains? settings key)
                                                            (registered? key)))
                                    setting/get         (fn [key]
                                                          (if (contains? settings key)
                                                            (get settings key)
                                                            (get-setting key)))]
          (is (= expected
                 (mt/user-http-request :crowberto :get 200 "testing/metabot/search-config"))))))))
