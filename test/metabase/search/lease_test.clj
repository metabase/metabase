(ns ^:synchronized metabase.search.lease-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.analytics-interface.core :as analytics]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.schema-migrations-test.impl :as migrations.impl]
   [metabase.config.core :as config]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.appdb.specialization.api :as specialization]
   [metabase.search.core :as search]
   [metabase.search.db :as search.db]
   [metabase.search.deadline :as search.deadline]
   [metabase.search.engine :as search.engine]
   [metabase.search.filter :as search.filter]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.lease :as lease]
   [metabase.search.models.search-index-metadata :as search-index-metadata]
   [metabase.search.spec :as search.spec]
   [metabase.search.worktree :as search.worktree]
   [metabase.test :as mt]
   [metabase.test.util :as tu]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [toucan2.core :as t2])
  (:import
   (java.sql Connection SQLException)
   (java.util.concurrent CountDownLatch TimeUnit)
   (java.util.concurrent.locks ReentrantReadWriteLock)))

(set! *warn-on-reflection* true)

(defn- with-current-schema! [f]
  (if (= :h2 (mdb/db-type))
    (mt/with-empty-h2-app-db!
      (f))
    (migrations.impl/with-temp-empty-app-db [_conn (mdb/db-type)]
      (mdb/setup-db! :create-sample-content? false)
      (f))))

;; These tests exercise a new table, so isolate them in an app DB migrated from the current changelog.
(use-fixtures :once with-current-schema!)

(defn- coordinate []
  {:engine "appdb", :version (str (random-uuid)), :lang_code "en"})

(defn- delete-coordinate! [{:keys [engine version lang_code]}]
  (t2/delete! :search_index_lease :engine engine :version version :lang_code lang_code))

(defn- lease-row? [{:keys [engine version lang_code]}]
  (t2/exists? :search_index_lease :engine engine :version version :lang_code lang_code))

(deftest acquire-release-and-coordinate-granularity-test
  (let [coordinate-a (coordinate)
        coordinate-b (assoc coordinate-a :engine "semantic")]
    (try
      (let [claim-a (lease/try-acquire! coordinate-a)
            claim-b (lease/try-acquire! coordinate-b)]
        (is (some? claim-a) "the first caller acquires a coordinate")
        (is (every? some? ((juxt :acquired_at :last_renewed_at :expires_at) claim-a)))
        (is (nil? (lease/try-acquire! coordinate-a)) "a live lease excludes the same coordinate")
        (is (some? claim-b) "a different engine does not contend")
        (is (false? (lease/release! (assoc claim-a :owner (str (random-uuid)))))
            "a non-owner cannot release the lease")
        (is (true? (lease/release! claim-a)))
        (is (some? (lease/try-acquire! coordinate-a)) "release makes the coordinate immediately available"))
      (finally
        (delete-coordinate! coordinate-a)
        (delete-coordinate! coordinate-b)))))

(deftest lease-survives-ddl-test
  (let [coordinate (coordinate)
        table      (keyword (str "search_lease_ddl_" (random-uuid)))]
    (try
      (is (:acquired?
           (lease/do-with-lease
            coordinate
            (fn []
              (let [where           [:and
                                     [:= :engine (:engine coordinate)]
                                     [:= :version (:version coordinate)]
                                     [:= :lang_code (:lang_code coordinate)]]
                    ;; Compare on the server, where both sides of the comparison are one temporal type.
                    lasts-a-minute? #(t2/exists? :search_index_lease
                                                 {:where [:and where
                                                          [:> :expires_at [:current-timestamp-plus-ms 60000 :utc]]]})]
                ;; Leave the lease live but short, so only the DDL's renewal can make it last another minute.
                (t2/query {:update :search_index_lease
                           :set    {:expires_at [:current-timestamp-plus-ms 30000 :utc]}
                           :where  where})
                (is (not (lasts-a-minute?)))
                (lease/do-with-ddl-connection
                 (fn [conn]
                   (t2/query conn {:create-table [table], :with-columns [[:id :integer]]})))
                (is (zero? (t2/count table)) "the DDL is visible outside the lifecycle connection")
                (is (lasts-a-minute?) "the DDL renews the lease")
                (is (nil? (lease/try-acquire! coordinate)) "DDL leaves the live lease in place"))))))
      (finally
        (t2/query {:drop-table [:if-exists table]})
        (delete-coordinate! coordinate)))))

(defn- postgres-backend-pid [^Connection conn]
  (with-open [statement (.createStatement conn)
              result    (.executeQuery statement "SELECT pg_catalog.pg_backend_pid()")]
    (.next result)
    (.getInt result 1)))

(defn- postgres-backend-exists? [^Connection conn pid]
  (with-open [statement (.prepareStatement conn "SELECT 1 FROM pg_catalog.pg_stat_activity WHERE pid = ?")]
    (.setInt statement 1 (int pid))
    (with-open [result (.executeQuery statement)]
      (.next result))))

(defn- set-postgres-session-timeouts! [^Connection conn {:keys [idle-ms lock-ms]}]
  (with-open [statement (.createStatement conn)]
    (when idle-ms
      (.execute statement (str "SET idle_in_transaction_session_timeout = " (long idle-ms))))
    (when lock-ms
      (.execute statement (str "SET lock_timeout = " (long lock-ms))))))

(deftest postgres-fence-timeouts-are-transaction-local-test
  (when (= :postgres (mdb/db-type))
    (let [coordinate (coordinate)
          claim      (lease/try-acquire! coordinate)
          context    {:claim claim, :lost? (atom false)}
          configured {:idle-ms 120000, :lock-ms 180000}
          capped     {:idle-ms 60000, :lock-ms 60000}
          timeouts   search.db/postgres-fence-timeouts-ms]
      (try
        (with-open [pool (mdb/single-connection-pool-data-source :postgres (mdb/data-source))]
          (let [[pid defaults]
                (with-open [conn (.getConnection pool)]
                  (let [pid      (postgres-backend-pid conn)
                        defaults (timeouts conn)]
                    (set-postgres-session-timeouts! conn configured)
                    (testing "An unleased transaction leaves the session limits alone"
                      (is (= configured (lease/do-in-fenced-transaction! conn timeouts))))
                    (binding [lease/*lease-context* context]
                      (testing "The fence caps both timeouts and commit restores the session values"
                        (is (= capped (lease/do-in-fenced-transaction! conn timeouts)))
                        (is (= configured (timeouts conn))))
                      (testing "Rollback also restores the session values"
                        (is (thrown-with-msg? Exception #"roll back fenced mutation"
                                              (lease/do-in-fenced-transaction!
                                               conn
                                               (fn [conn]
                                                 (is (= capped (timeouts conn)))
                                                 (throw (ex-info "roll back fenced mutation" {}))))))
                        (is (= configured (timeouts conn))))
                      (testing "A shorter configured lock timeout survives an idle timeout change"
                        (set-postgres-session-timeouts! conn {:lock-ms 5000})
                        (is (= {:idle-ms 60000, :lock-ms 5000} (lease/do-in-fenced-transaction! conn timeouts)))))
                    [pid defaults]))]
            (testing "The pool resets the session before the next checkout"
              (with-open [conn (.getConnection pool)]
                (is (= pid (postgres-backend-pid conn)))
                (is (= defaults (timeouts conn)))))))
        (finally
          (delete-coordinate! coordinate))))))

(deftest postgres-pool-replaces-an-idle-fenced-connection-test
  (when (= :postgres (mdb/db-type))
    (let [coordinate (coordinate)
          claim      (lease/try-acquire! coordinate {:lease-duration (t/seconds 5)})
          context    {:claim claim, :lost? (atom false)}]
      (try
        (with-open [pool (mdb/single-connection-pool-data-source :postgres (mdb/data-source))]
          (let [[pid defaults]
                (with-open [conn (.getConnection pool)]
                  [(postgres-backend-pid conn) (search.db/postgres-fence-timeouts-ms conn)])]
            (with-open [conn (.getConnection pool)]
              (set-postgres-session-timeouts! conn {:idle-ms 0})
              (binding [lease/*lease-context* context]
                (is (thrown? Exception
                             (lease/do-in-fenced-transaction!
                              conn
                              (fn [conn]
                                (is (= 5000 (:idle-ms (search.db/postgres-fence-timeouts-ms conn))))
                                (t2/with-connection [observer (mdb/app-db)]
                                  (is (true? (tu/poll-until 15000
                                                            (not (postgres-backend-exists? observer pid))))))
                                ;; Report the server-terminated connection to the pool before returning it.
                                (postgres-backend-pid conn)))))))
            (with-open [conn (.getConnection pool)]
              (is (not= pid (postgres-backend-pid conn)))
              (is (= defaults (search.db/postgres-fence-timeouts-ms conn))))))
        (finally
          (delete-coordinate! coordinate))))))

(deftest postgres-ends-an-idle-standalone-renewal-test
  (when (= :postgres (mdb/db-type))
    (let [coordinate  (coordinate)
          claim       (lease/try-acquire! coordinate {:lease-duration (t/seconds 5)})
          lock-owner! (mt/original-fn #'search.db/lock-lease-owner!)
          renew-row!  (mt/original-fn #'search.db/renew-lease!)]
      (try
        (t2/with-connection [conn (mdb/app-db)]
          (set-postgres-session-timeouts! conn {:idle-ms 0, :lock-ms 0})
          (mt/with-dynamic-fn-redefs [search.db/lock-lease-owner! (fn [conn coordinate owner]
                                                                    (is (= {:idle-ms 5000, :lock-ms 1250}
                                                                           (search.db/postgres-fence-timeouts-ms conn)))
                                                                    (lock-owner! conn coordinate owner))
                                      search.db/renew-lease!      (fn [conn coordinate owner duration-ms]
                                                                    ;; Pause after the owner-row lock and before renewal sends its UPDATE.
                                                                    (let [pid (postgres-backend-pid conn)]
                                                                      (t2/with-connection [observer (mdb/app-db)]
                                                                        (is (true? (tu/poll-until 15000
                                                                                                  (not (postgres-backend-exists? observer pid)))))))
                                                                    (renew-row! conn coordinate owner duration-ms))]
            (is (thrown? Exception (lease/renew! conn claim)))))
        (let [replacement (lease/try-acquire! coordinate)]
          (is (:taken-over? replacement))
          (is (false? (lease/release! claim)))
          (when replacement
            (is (true? (lease/release! replacement)))))
        (finally
          (delete-coordinate! coordinate))))))

(deftest postgres-fence-lock-timeout-rolls-back-mutation-test
  (when (= :postgres (mdb/db-type))
    (let [{:keys [version lang_code] :as coordinate} (coordinate)
          table      (keyword (str "search_lease_wait_" (random-uuid)))
          claim      (lease/try-acquire! coordinate {:lease-duration (t/seconds 20)})
          context    {:claim claim, :lost? (atom false)}]
      (try
        (t2/query {:create-table [table], :with-columns [[:id :integer]]})
        (t2/with-transaction [reader (mdb/app-db)]
          (is (zero? (t2/count :conn reader table)) "hold a reader lock until the fenced mutation returns")
          (t2/with-connection [writer (mdb/app-db)]
            ;; Bound the test even if the fence fails to install its shorter timeout.
            (set-postgres-session-timeouts! writer {:idle-ms 0, :lock-ms 8000})
            (let [error (try
                          (binding [lease/*lease-context* context]
                            (lease/do-in-fenced-transaction!
                             writer
                             (fn [conn]
                               (is (= {:idle-ms 20000, :lock-ms 5000} (search.db/postgres-fence-timeouts-ms conn)))
                               (t2/insert! :conn conn :model/SearchIndexMetadata
                                           {:engine     :appdb
                                            :version    version
                                            :lang_code  lang_code
                                            :status     :pending
                                            :index_name (name table)})
                               (search.db/drop-search-index-table! conn table))))
                          (catch Exception e e))]
              (is (some #(and (instance? SQLException %) (= "55P03" (.getSQLState ^SQLException %)))
                        (when (instance? Throwable error) (u/full-exception-chain error))))
              (is (false? @(:lost? context)))
              (is (not (t2/exists? :conn writer :model/SearchIndexMetadata :engine :appdb :version version)))
              (is (= {:idle-ms 0, :lock-ms 8000} (search.db/postgres-fence-timeouts-ms writer)))
              (is (lease/renew! writer claim) "the owner can still renew after the failed mutation"))))
        (finally
          (t2/delete! :model/SearchIndexMetadata :engine :appdb :version version)
          (search.db/drop-search-index-table-if-exists! table)
          (delete-coordinate! coordinate))))))

(deftest expired-lease-can-be-reclaimed-test
  (let [coordinate (coordinate)]
    (try
      (let [first-claim (lease/try-acquire! coordinate)]
        (t2/update! :search_index_lease
                    {:engine    (:engine first-claim)
                     :version   (:version first-claim)
                     :lang_code (:lang_code first-claim)}
                    {:expires_at [:current-timestamp-plus-ms -60000 :utc]})
        (let [replacement (lease/try-acquire! coordinate)]
          (is (some? replacement))
          (is (not= (:owner first-claim) (:owner replacement)))
          (is (false? (lease/renew! first-claim)) "the expired owner cannot renew after takeover")
          (is (false? (lease/release! first-claim)) "the expired owner cannot release the replacement")
          (is (true? (lease/release! replacement)))))
      (finally
        (delete-coordinate! coordinate)))))

(deftest takeover-writes-nothing-once-another-worker-took-the-row-test
  ;; Two workers find the same lease expired. The one that writes second must not replace the first's new lease.
  (let [coordinate (coordinate)
        status     (mt/original-fn #'search.db/lease-status)
        read       (promise)
        resume     (promise)]
    (try
      (lease/try-acquire! coordinate)
      (t2/update! :search_index_lease
                  :engine (:engine coordinate) :version (:version coordinate) :lang_code (:lang_code coordinate)
                  {:expires_at [:current-timestamp-plus-ms -60000 :utc]})
      (let [late   (future
                     (mt/with-dynamic-fn-redefs [search.db/lease-status (fn [& args]
                                                                          (u/prog1 (apply status args)
                                                                            (deliver read true)
                                                                            (deref resume 5000 nil)))]
                       (lease/try-acquire! coordinate)))
            _      (is (true? (deref read 5000 false)))
            winner (lease/try-acquire! coordinate)]
        (deliver resume true)
        (is (some? winner))
        (is (nil? @late))
        (is (= (:owner winner)
               (t2/select-one-fn :owner :search_index_lease
                                 :engine (:engine coordinate) :version (:version coordinate)
                                 :lang_code (:lang_code coordinate)))))
      (finally
        (deliver resume true)
        (delete-coordinate! coordinate)))))

(deftest acquisition-collects-unrelated-expired-leases-test
  (let [expired-coordinate (coordinate)
        new-coordinate     (coordinate)]
    (try
      (let [expired-claim (lease/try-acquire! expired-coordinate)]
        (t2/update! :search_index_lease
                    {:engine    (:engine expired-claim)
                     :version   (:version expired-claim)
                     :lang_code (:lang_code expired-claim)}
                    {:expires_at [:current-timestamp-plus-ms -60000 :utc]})
        (is (:acquired? (lease/do-with-lease new-coordinate (constantly :done))))
        (is (nil? (t2/select-one :search_index_lease
                                 :engine (:engine expired-coordinate)
                                 :version (:version expired-coordinate)
                                 :lang_code (:lang_code expired-coordinate)))
            "the bounded pre-acquisition collection removes abandoned coordinates"))
      (finally
        (delete-coordinate! expired-coordinate)
        (delete-coordinate! new-coordinate)))))

(deftest do-with-lease-test
  (let [coordinate (coordinate)]
    (try
      (testing "the body runs and the lease is released"
        (is (= {:acquired? true, :result :done}
               (lease/do-with-lease coordinate (constantly :done))))
        (is (nil? (t2/select-one :search_index_lease
                                 :engine (:engine coordinate)
                                 :version (:version coordinate)
                                 :lang_code (:lang_code coordinate)))))
      (testing "the body is skipped while another owner holds the lease"
        (let [claim (lease/try-acquire! coordinate)
              ran?  (atom false)]
          (is (= {:acquired? false}
                 (lease/do-with-lease coordinate #(reset! ran? true) {:wait? false})))
          (is (false? @ran?))
          (lease/release! claim)))
      (testing "the lease is released when the body throws"
        (is (thrown-with-msg? Exception #"boom"
                              (lease/do-with-lease coordinate #(throw (Exception. "boom")))))
        (is (some? (lease/try-acquire! coordinate))))
      (finally
        (delete-coordinate! coordinate)))))

(deftest busy-lease-waits-without-skipping-work-test
  (let [coordinate (coordinate)
        first-claim (lease/try-acquire! coordinate)
        ran?        (promise)
        waiter      (future (lease/do-with-lease coordinate
                                                 (fn [] (deliver ran? true) true)
                                                 {:acquire-retry-interval-ms 5}))]
    (try
      (is (= ::waiting (deref ran? 50 ::waiting)))
      (lease/release! first-claim)
      (is (= {:acquired? true, :result true} (deref waiter 5000 ::timed-out)))
      (finally
        (future-cancel waiter)
        (delete-coordinate! coordinate)))))

(deftest busy-lease-wait-gives-up-after-timeout-test
  (let [coordinate  (coordinate)
        first-claim (lease/try-acquire! coordinate)]
    (try
      (is (= {:acquired? false}
             (lease/do-with-lease coordinate
                                  (fn [] (throw (ex-info "should not run" {})))
                                  {:acquire-retry-interval-ms 5
                                   :acquire-timeout-ms        50})))
      (finally
        (lease/release! first-claim)
        (delete-coordinate! coordinate)))))

(deftest persistent-heartbeat-errors-eventually-stop-local-work-test
  (let [coordinate (coordinate)
        acquire!   (mt/original-fn #'lease/try-acquire!)]
    (try
      (mt/with-dynamic-fn-redefs [lease/try-acquire!
                                  (fn [coordinate _opts]
                                    ;; Start the short local deadline after the database has granted the lease.
                                    (when-let [claim (acquire! coordinate {})]
                                      (assoc claim
                                             :lease-duration (t/millis 40)
                                             :last-renewal-start-ns (System/nanoTime))))
                                  lease/renew! (fn [_claim] (throw (Exception. "db unavailable")))]
        (is (thrown-with-msg?
             Exception
             #"lease was lost"
             (lease/do-with-lease
              coordinate
              (fn []
                (tu/poll-until 5000 @(:lost? lease/*lease-context*))
                (lease/throw-if-lost!))
              {:heartbeat-interval-ms 5}))))
      (finally
        (delete-coordinate! coordinate)))))

(deftest renewal-in-flight-at-release-is-not-reported-test
  (doseq [[label finish-renewal] [["a renewal that finds no row to renew" (constantly false)]
                                  ["a renewal that fails" #(throw (Exception. "connection closed"))]]]
    (testing (str label " after the run ends is neither a lost lease nor a heartbeat error")
      (let [coordinate       (coordinate)
            events           (atom [])
            steps            (atom [])
            in-flight        (promise)
            stopping         (promise)
            await-heartbeat! (mt/original-fn #'lease/await-heartbeat!)
            release!         (mt/original-fn #'lease/release!)]
        (try
          (mt/with-dynamic-fn-redefs [analytics/inc!         (fn [metric & [labels]]
                                                               (when (= :metabase-search/reindex-lease-events metric)
                                                                 (swap! events conj (:event labels))))
                                      ;; The run has told the heartbeat to stop by the time it waits for it.
                                      lease/await-heartbeat! (fn [heartbeat]
                                                               (deliver stopping true)
                                                               (await-heartbeat! heartbeat))
                                      lease/release!         (fn [claim]
                                                               (swap! steps conj :released)
                                                               (release! claim))
                                      lease/renew!           (fn [_claim]
                                                               (deliver in-flight true)
                                                               (swap! steps conj (if (deref stopping 5000 false)
                                                                                   :renewal-finished
                                                                                   :never-stopped))
                                                               (finish-renewal))]
            (is (= {:acquired? true, :result :done}
                   (lease/do-with-lease coordinate
                                        (fn []
                                          (is (true? (deref in-flight 5000 false)))
                                          :done)
                                        {:heartbeat-interval-ms 5})))
            (is (= [:renewal-finished :released] @steps)
                "the lease is released only after the renewal ends")
            (is (= [:acquired] (remove #{:busy} @events))))
          (finally
            (delete-coordinate! coordinate)))))))

(deftest analytics-failure-cannot-leak-lease-test
  (let [coordinate (coordinate)]
    (try
      (mt/with-dynamic-fn-redefs [analytics/inc! (fn [& _] (throw (Exception. "metrics unavailable")))
                                  analytics/observe! (fn [& _] (throw (Exception. "metrics unavailable")))]
        (is (= {:acquired? true, :result :done}
               (lease/do-with-lease coordinate (constantly :done)))))
      (is (nil? (t2/select-one :search_index_lease
                               :engine (:engine coordinate)
                               :version (:version coordinate)
                               :lang_code (:lang_code coordinate))))
      (finally
        (delete-coordinate! coordinate)))))

(deftest renew-test
  (let [coordinate (coordinate)]
    (try
      (let [claim (lease/try-acquire! coordinate)]
        (is (true? (lease/renew! claim)))
        (is (false? (lease/renew! (assoc claim :owner (str (random-uuid)))))))
      (finally
        (delete-coordinate! coordinate)))))

(deftest acquisition-commits-independently-of-caller-transaction-test
  (let [coordinate (coordinate)
        claim      (atom nil)]
    (try
      (is (thrown-with-msg? Exception #"roll back caller"
                            (t2/with-transaction [_conn]
                              (reset! claim (lease/try-acquire! coordinate))
                              (throw (Exception. "roll back caller")))))
      (is (= (:owner @claim)
             (t2/select-one-fn :owner :search_index_lease
                               :engine (:engine coordinate)
                               :version (:version coordinate)
                               :lang_code (:lang_code coordinate)))
          "the lease is visible even though the caller's ambient transaction rolled back")
      (finally
        (delete-coordinate! coordinate)))))

(deftest release-commits-independently-of-caller-transaction-test
  (let [coordinate (coordinate)
        claim      (lease/try-acquire! coordinate)]
    (try
      (is (thrown-with-msg? Exception #"roll back caller"
                            (t2/with-transaction [_conn]
                              (is (true? (lease/release! claim)))
                              (throw (Exception. "roll back caller")))))
      (is (nil? (t2/select-one :search_index_lease
                               :engine (:engine coordinate)
                               :version (:version coordinate)
                               :lang_code (:lang_code coordinate)))
          "release remains committed when the caller's ambient transaction rolls back")
      (finally
        (delete-coordinate! coordinate)))))

(deftest lease-holds-locale-stable-test
  (let [coordinate (assoc (coordinate) :lang_code "en")]
    (try
      (binding [i18n/*site-locale-override* "de"]
        (is (= {:acquired? true, :result "en"}
               (lease/do-with-lease coordinate i18n/site-locale-string))))
      (finally
        (delete-coordinate! coordinate)))))

(deftest obsolete-locale-coordinate-is-fenced-test
  (let [wrong-locale (if (= "zz" (i18n/site-locale-string)) "yy" "zz")
        coordinate   (assoc (coordinate) :site-locale wrong-locale)]
    (try
      (is (thrown-with-msg?
           Exception
           #"coordinate became obsolete"
           (lease/do-with-lease coordinate lease/assert-coordinate-current!)))
      (finally
        (delete-coordinate! coordinate)))))

(deftest locale-change-does-not-obsolete-a-localeless-lease-test
  (let [wrong-locale (if (= "zz" (i18n/site-locale-string)) "yy" "zz")
        changed      (fn [coordinate]
                       (assoc coordinate :site-locale wrong-locale))
        semantic     (assoc (coordinate) :engine "semantic", :lang_code "")]
    (try
      (testing "a lease whose coordinate names no locale, the semantic engine's, survives a site locale change"
        (is (= {:acquired? true, :result nil}
               (lease/do-with-lease (changed semantic) lease/assert-coordinate-current!))))
      (testing "an app-DB lease names its locale, so the same change aborts it"
        (is (thrown-with-msg?
             Exception
             #"coordinate became obsolete"
             (lease/do-with-lease (changed (coordinate)) lease/assert-coordinate-current!))))
      (finally
        (delete-coordinate! semantic)))))

(deftest stale-owner-is-fenced-test
  (let [coordinate (coordinate)]
    (try
      (let [claim   (lease/try-acquire! coordinate)
            context {:claim claim, :lost? (atom false)}]
        (t2/update! :search_index_lease
                    {:engine    (:engine claim)
                     :version   (:version claim)
                     :lang_code (:lang_code claim)}
                    {:owner (str (random-uuid))})
        (let [error (try
                      (binding [lease/*lease-context* context]
                        (lease/assert-current!))
                      nil
                      (catch Exception e e))]
          (is (= ::lease/lease-lost (:type (ex-data error))))
          (is (true? @(:lost? context)))
          (is (thrown? Exception
                       (binding [lease/*lease-context* context]
                         (lease/throw-if-lost!))))))
      (finally
        (delete-coordinate! coordinate)))))

(deftest stale-owner-cannot-activate-pending-index-test
  (let [version    (str (random-uuid))
        index-name (str (random-uuid))
        coordinate {:engine "appdb", :version version, :lang_code (i18n/site-locale-string)}]
    (try
      (is (true? (search-index-metadata/create-pending! :appdb version index-name)))
      (is (thrown-with-msg?
           Exception
           #"lease was lost"
           (lease/do-with-lease
            coordinate
            (fn []
              (let [{:keys [engine version lang_code]} (:claim lease/*lease-context*)]
                (t2/update! :search_index_lease
                            {:engine engine, :version version, :lang_code lang_code}
                            {:owner (str (random-uuid))}))
              (t2/with-connection [conn (mdb/app-db)]
                (lease/do-in-fenced-transaction!
                 conn
                 #(search-index-metadata/activate-named-pending!
                   % :appdb version index-name)))))))
      (is (= :pending
             (t2/select-one-fn :status :model/SearchIndexMetadata
                               :engine :appdb :version version :index_name index-name))
          "the ownership check and metadata rotation share a transaction")
      (finally
        (t2/delete! :model/SearchIndexMetadata :engine :appdb :version version)
        (delete-coordinate! coordinate)))))

(deftest fenced-mutation-locks-out-takeover-until-commit-test
  (let [coordinate (coordinate)
        version    (:version coordinate)
        index-name (str (random-uuid))
        allow-write (promise)
        writer      (atom nil)
        contender   (atom nil)]
    (try
      (let [lease-duration (t/millis 200)
            claim          (lease/try-acquire! coordinate {:lease-duration lease-duration})
            context        {:claim claim, :lost? (atom false)}
            fence-held     (promise)]
        (reset! writer
                (binding [lease/*lease-context* context]
                  (future
                    (t2/with-connection [conn (mdb/app-db)]
                      (lease/do-in-fenced-transaction!
                       conn
                       #(do
                          ;; This test holds the fence past expiry to exercise the contender's lock-wait budget.
                          (when (= :postgres (mdb/db-type))
                            (search.db/set-local-postgres-fence-timeouts! % {:idle-ms 0}))
                          (deliver fence-held true)
                          @allow-write
                          (t2/insert! :conn % :model/SearchIndexMetadata
                                      {:engine :appdb, :version version
                                       :lang_code (:lang_code coordinate), :status :pending
                                       :index_name index-name})))))))
        (is (true? (deref fence-held 5000 false)))
        ;; Let the database lease expire while the fenced transaction still owns the row lock.
        (let [db-now      #(:now (t2/query-one {:select [[[:current-timestamp] :now]]}))
              fence-taken (db-now)]
          (tu/poll-until 5000 (t/after? (db-now) (t/plus fence-taken lease-duration))))
        (testing "A blocked lease attempt exhausts its budget while the fenced writer stays open"
          (let [attempt (future
                          (lease/do-with-lease coordinate
                                               #(throw (ex-info "Still fenced" {}))
                                               {:acquire-timeout-ms 200}))]
            (try
              (is (= {:acquired? false} (deref attempt 3000 ::blocked)))
              (finally
                (future-cancel attempt)))))
        ;; Only the original owner needs to expire quickly. The contender must survive its lock wait.
        (reset! contender (future (lease/try-acquire! coordinate {:lease-duration (t/minutes 1)})))
        (is (= ::blocked (deref @contender 50 ::blocked))
            "takeover waits for the transaction containing the protected mutation")
        (deliver allow-write true)
        (is (= 1 (deref @writer 5000 ::timed-out)))
        (let [replacement (deref @contender 5000 ::timed-out)]
          (is (map? replacement))
          (is (= index-name
                 (t2/select-one-fn :index_name :model/SearchIndexMetadata
                                   :engine :appdb :version version :status :pending)))
          (when (map? replacement)
            (lease/release! replacement))))
      (finally
        (deliver allow-write true)
        (some-> @writer future-cancel)
        (some-> @contender future-cancel)
        (t2/delete! :model/SearchIndexMetadata :engine :appdb :version version)
        (delete-coordinate! coordinate)))))

(deftest fenced-mutation-commits-independently-of-ambient-transaction-test
  (let [coordinate (coordinate)
        version    (:version coordinate)
        index-name (str (random-uuid))
        claim      (lease/try-acquire! coordinate)
        context    {:claim claim, :lost? (atom false)}]
    (try
      (is (thrown-with-msg?
           Exception
           #"roll back caller"
           (t2/with-transaction [_outer-conn]
             (binding [lease/*lease-context* context]
               (t2/with-connection [conn (mdb/app-db)]
                 (lease/do-in-fenced-transaction!
                  conn
                  #(t2/insert! :conn % :model/SearchIndexMetadata
                               {:engine :appdb, :version version, :lang_code (:lang_code coordinate)
                                :status :pending, :index_name index-name}))))
             (throw (Exception. "roll back caller")))))
      (is (= index-name
             (t2/select-one-fn :index_name :model/SearchIndexMetadata
                               :engine :appdb :version version :status :pending))
          "the independent mutation is not rolled back with the caller's connection")
      (finally
        (lease/release! claim)
        (t2/delete! :model/SearchIndexMetadata :engine :appdb :version version)
        (delete-coordinate! coordinate)))))

(deftest unleased-in-transaction-mutations-join-the-caller-connection-test
  (let [version    (str (random-uuid))
        index-name (str (random-uuid))
        insert!    #(t2/insert! :conn % :model/SearchIndexMetadata
                                {:engine :appdb, :version version, :lang_code "en"
                                 :status :pending, :index_name index-name})]
    (try
      (testing "an unleased mutation sees the caller's uncommitted rows and rolls back with it"
        (is (thrown-with-msg?
             Exception
             #"roll back caller"
             (t2/with-transaction [_outer-conn]
               (t2/insert! :model/SearchIndexMetadata
                           {:engine :appdb, :version version, :lang_code "en"
                            :status :active, :index_name (str index-name "-active")})
               (lease/do-with-mutation-connection
                (fn [conn]
                  (is (= 1 (t2/count :conn conn :model/SearchIndexMetadata :engine :appdb :version version)))
                  (insert! conn)))
               (throw (Exception. "roll back caller")))))
        (is (nil? (t2/select-one-fn :index_name :model/SearchIndexMetadata :engine :appdb :version version))))
      (finally
        (t2/delete! :model/SearchIndexMetadata :engine :appdb :version version)))))

(deftest concurrent-acquisition-elects-one-owner-test
  (let [coordinate (coordinate)
        ready      (CountDownLatch. 2)
        start      (CountDownLatch. 1)
        contend    (fn []
                     (.countDown ready)
                     (.await start)
                     (lease/try-acquire! coordinate))
        contenders [(future (contend)) (future (contend))]]
    (try
      (is (.await ready 5 TimeUnit/SECONDS))
      (.countDown start)
      (let [claims (mapv deref contenders)]
        (is (= 1 (count (filter some? claims))))
        (lease/release! (first (filter some? claims))))
      (finally
        (.countDown start)
        (run! future-cancel contenders)
        (delete-coordinate! coordinate)))))

(deftest ambient-transaction-refused-test
  (let [coordinate (coordinate)
        events     (atom [])]
    (mt/with-dynamic-fn-redefs [analytics/inc! (fn [metric labels & _] (swap! events conj [metric labels]))]
      (is (thrown-with-msg?
           Exception
           #"cannot be acquired inside an app-db transaction"
           (t2/with-transaction [_conn]
             (lease/do-with-lease coordinate (fn [] (throw (Exception. "must not run")))))))
      (is (nil? (t2/select-one :search_index_lease :engine (:engine coordinate) :version (:version coordinate)))
          "nothing was acquired")
      (is (=? [[:metabase-search/reindex-lease-events {:engine "appdb", :event :refused-in-transaction}]]
              @events)
          "the refusal is visible in the lease-events metric"))))

(deftest fence-rejects-lease-that-expired-in-open-transaction-test
  (when (contains? #{:h2 :postgres :mysql} (mdb/db-type))
    (let [coordinate (coordinate)
          claim      (lease/try-acquire! coordinate)]
      (try
        (t2/with-connection [conn (mdb/app-db)]
          (mdb/do-with-independent-connection-transaction
           conn
           (fn [conn]
             ;; Establish the original transaction's timestamp before the lease expires on another connection.
             (t2/query-one conn {:select [[[:current-timestamp 6] :now]]})
             (t2/with-connection [other (mdb/app-db)]
               (let [expired-at (:expires_at (search.db/lease-times other 20))]
                 (t2/update! :conn other :search_index_lease
                             :engine (:engine coordinate) :version (:version coordinate) :lang_code (:lang_code coordinate)
                             {:expires_at expired-at})
                 (tu/poll-until 5000 (not (search.db/live-lease? other coordinate (:owner claim))))))
             (is (false? (lease/renew! conn claim))))))
        (finally
          (delete-coordinate! coordinate))))))

(deftest renewal-checks-expiry-after-the-owner-row-unlocks-test
  (let [coordinate (coordinate)
        claim      (lease/try-acquire! coordinate)
        locked     (promise)
        expire     (promise)
        waiting    (promise)
        lock-owner (mt/original-fn #'search.db/lock-lease-owner!)
        writer     (future
                     (t2/with-transaction [conn]
                       (lock-owner conn coordinate (:owner claim))
                       (deliver locked true)
                       (deref expire 5000 nil)
                       (let [now (:now (search.db/lease-times conn 0))]
                         (t2/update! :conn conn :search_index_lease coordinate {:expires_at now}))))]
    (try
      (is (true? (deref locked 5000 false)))
      (mt/with-dynamic-fn-redefs [search.db/lock-lease-owner! (fn [& args]
                                                                (deliver waiting true)
                                                                (apply lock-owner args))]
        (let [renewal (future (lease/renew! claim))]
          (try
            (is (true? (deref waiting 5000 false)))
            (is (= ::blocked (deref renewal 50 ::blocked)))
            (deliver expire true)
            (is (false? (deref renewal 5000 ::timed-out)))
            (finally
              (future-cancel renewal)))))
      (finally
        (deliver expire true)
        (deref writer 5000 nil)
        (delete-coordinate! coordinate)))))

(deftest interrupted-acquisition-removes-its-written-owner-test
  (let [coordinate (coordinate)]
    (try
      (mt/with-dynamic-fn-redefs [search.db/live-lease? (fn [& _] (throw (InterruptedException. "Verification interrupted")))]
        (let [error (try
                      (lease/try-acquire! coordinate)
                      (catch Exception e e))]
          (is (instance? InterruptedException (ex-cause error)))
          (is (= "Verification interrupted" (ex-message (ex-cause error))))))
      (is (not (t2/exists? :search_index_lease :engine (:engine coordinate)
                           :version (:version coordinate) :lang_code (:lang_code coordinate))))
      (is (some? (lease/try-acquire! coordinate)))
      (finally
        (delete-coordinate! coordinate)))))

(defn- committed-owner? [owner]
  ;; Lease operations bind their own connection, so open another to see only committed rows.
  (with-open [^Connection other (.getConnection ^javax.sql.DataSource (mdb/app-db))]
    (t2/exists? :conn other :search_index_lease :owner owner)))

(deftest acquisition-confirms-its-claim-after-the-write-commits-test
  (let [coordinate  (coordinate)
        live-lease? (dynamic-redefs/original-fn #'search.db/live-lease?)
        committed?  (atom nil)]
    (try
      (mt/with-dynamic-fn-redefs [search.db/live-lease? (fn [conn where owner]
                                                          (reset! committed? (committed-owner? owner))
                                                          (live-lease? conn where owner))]
        (is (some? (lease/try-acquire! coordinate))))
      (is (true? @committed?))
      (finally
        (delete-coordinate! coordinate)))))

(deftest claim-committed-after-the-deadline-is-removed-test
  (let [coordinate        (coordinate)
        deadline          (u/deadline-in 2000)
        insert!           (dynamic-redefs/original-fn #'search.db/insert-lease!)
        delete!           (dynamic-redefs/original-fn #'search.db/delete-lease!)
        owner             (atom nil)
        committed-before? (atom nil)]
    (try
      (mt/with-dynamic-fn-redefs [search.db/insert-lease! (fn [conn row]
                                                            (reset! owner (:owner row))
                                                            (while (not (u/deadline-passed? deadline))
                                                              (Thread/sleep 5))
                                                            (insert! conn row))
                                  search.db/delete-lease! (fn [conn engine version lang-code owner]
                                                            (reset! committed-before? (committed-owner? owner))
                                                            (delete! conn engine version lang-code owner))]
        (is (nil? (lease/try-acquire! coordinate {:deadline deadline}))))
      (is (some? @owner))
      (is (true? @committed-before?) "the claim committed before its removal")
      (is (not (committed-owner? @owner)))
      (finally
        (delete-coordinate! coordinate)))))

(deftest postgres-lease-lifecycle-transactions-limit-idle-time-test
  ;; A node that froze before committing would otherwise hold the lease row until its connection dies.
  (when (= :postgres (mdb/db-type))
    (let [coordinate (coordinate)
          seen       (atom {})
          record     (fn [step var]
                       (let [f (mt/original-fn var)]
                         (fn [conn & args]
                           (swap! seen assoc step (:idle-ms (search.db/postgres-fence-timeouts-ms conn)))
                           (apply f conn args))))]
      (try
        (mt/with-dynamic-fn-redefs
          [search.db/insert-lease!           (record :write #'search.db/insert-lease!)
           search.db/live-lease?             (record :confirm #'search.db/live-lease?)
           search.db/collect-expired-leases! (record :collect #'search.db/collect-expired-leases!)
           search.db/delete-lease!           (record :release #'search.db/delete-lease!)]
          (is (true? (:acquired? (lease/do-with-lease coordinate (constantly nil)
                                                      {:lease-duration (t/seconds 5), :wait? false})))))
        ;; Collection deletes other coordinates' leases, so it takes the default lease's limit, capped at a minute.
        (is (= {:write 5000, :confirm 5000, :collect 60000, :release 5000} @seen))
        (finally
          (delete-coordinate! coordinate))))))

(deftest postgres-lock-limit-ends-with-its-transaction-test
  ;; A transaction-pooling proxy such as PgBouncer can run each autocommit statement on a different server connection.
  (when (= :postgres (mdb/db-type))
    (t2/with-connection [^Connection conn (mdb/app-db)]
      (let [lock-ms  #(:lock-ms (search.db/postgres-fence-timeouts-ms conn))
            original (lock-ms)
            state    #(hash-map :autocommit? (.getAutoCommit conn), :lock-ms (lock-ms))]
        (try
          (set-postgres-session-timeouts! conn {:lock-ms 5000})
          (testing "an autocommit connection gets a transaction that holds the limit"
            (is (= {:autocommit? false, :lock-ms 1234} (mdb/do-with-lock-timeout conn 1234 state)))
            (is (= {:autocommit? true, :lock-ms 5000} (state))))
          (testing "an open transaction gets its limit back after the call, and after a thrown exception"
            (t2/with-transaction [_ conn]
              (mdb/do-with-lock-timeout conn 1234 (constantly nil))
              (is (= 5000 (lock-ms)))
              (is (thrown? clojure.lang.ExceptionInfo
                           (mdb/do-with-lock-timeout conn 1234 #(throw (ex-info "thunk failed" {})))))
              (is (= 5000 (lock-ms)))))
          (testing "a database error in an open transaction reaches the caller, with the failed restore attached"
            (let [error (try
                          (t2/with-transaction [_ conn]
                            (mdb/do-with-lock-timeout
                             conn 1234
                             #(with-open [statement (.createStatement conn)]
                                (.execute statement "SELECT missing_lock_limit_column"))))
                          (catch Exception e
                            (some #(when (instance? SQLException %) %) (u/full-exception-chain e))))]
              (is (= {:sql-state "42703", :suppressed? true}
                     {:sql-state   (.getSQLState ^SQLException error)
                      :suppressed? (boolean (seq (.getSuppressed ^SQLException error)))}))))
          (testing "a shorter session limit is kept"
            (set-postgres-session-timeouts! conn {:lock-ms 500})
            (is (= 500 (mdb/do-with-lock-timeout conn 1234 lock-ms))))
          (finally
            (set-postgres-session-timeouts! conn {:lock-ms original})))))))

(deftest postgres-lease-insert-conflict-keeps-the-transaction-test
  (when (= :postgres (mdb/db-type))
    (let [coordinate (coordinate)
          claim      (lease/try-acquire! coordinate)]
      (try
        (t2/with-connection [conn (mdb/app-db)]
          (t2/with-transaction [_ conn]
            (is (false? (search.db/insert-lease! conn (-> claim
                                                          (select-keys [:engine :version :lang_code
                                                                        :acquired_at :last_renewed_at :expires_at])
                                                          (assoc :owner (str (random-uuid)))))))
            (is (search.db/live-lease? conn coordinate (:owner claim))
                "the transaction still runs statements")))
        (finally
          (delete-coordinate! coordinate))))))

(deftest failed-lock-timeout-restore-removes-its-written-owner-test
  (let [coordinate   (coordinate)
        with-timeout (dynamic-redefs/original-fn #'mdb/do-with-lock-timeout)
        failed?      (atom false)]
    (try
      ;; The limit around the claim write returns the claim once its row commits. Fail restoring that limit, once,
      ;; so the cleanup that releases the row runs normally.
      (mt/with-dynamic-fn-redefs [mdb/do-with-lock-timeout
                                  (fn [conn timeout-ms thunk]
                                    (let [result (with-timeout conn timeout-ms thunk)]
                                      (when (and (:owner result) (compare-and-set! failed? false true))
                                        (is (committed-owner? (:owner result)))
                                        (throw (SQLException. "Restoring the lock timeout failed" "40001"
                                                              (if (= :mysql (mdb/db-type)) 1205 40001))))
                                      result))]
        (is (thrown-with-msg? Exception #"Restoring the lock timeout failed"
                              (lease/try-acquire! coordinate))))
      (is (not (t2/exists? :search_index_lease :engine (:engine coordinate)
                           :version (:version coordinate) :lang_code (:lang_code coordinate)))
          "the committed owner row is released")
      (finally
        (delete-coordinate! coordinate)))))

(deftest acquisition-times-out-waiting-for-restore-test
  (let [coordinate (coordinate)
        ^ReentrantReadWriteLock lock (:lock (mdb/app-db))]
    (.. lock writeLock lock)
    (try
      (let [attempt (future (lease/do-with-lease coordinate
                                                 (fn [] (throw (ex-info "Restore still owns the gate" {})))
                                                 {:acquire-timeout-ms 100, :wait? false}))]
        (is (= {:acquired? false} (deref attempt 3000 ::waiting))))
      (finally
        (.. lock writeLock unlock)
        (delete-coordinate! coordinate)))))

(deftest successful-fence-advances-heartbeat-deadline-test
  (let [coordinate (coordinate)
        claim      (lease/try-acquire! coordinate)
        deadline   (atom 0)
        context    {:claim claim, :lost? (atom false), :last-renewal-start-ns deadline}]
    (try
      (binding [lease/*lease-context* context]
        (t2/with-connection [conn (mdb/app-db)]
          (lease/do-in-fenced-transaction! conn (fn [_conn] nil))))
      (is (pos? @deadline) "a fenced mutation counts as a renewal for the heartbeat's fail-safe")
      (finally
        (lease/release! claim)
        (delete-coordinate! coordinate)))))

(deftest coordination-pool-follows-the-app-db-test
  (let [pool #(mc/with-slot-lock @#'lease/coordination-pool
                (#'lease/coordination-data-source))
        id   (mdb/unique-identifier)
        ours (pool)]
    (is (identical? ours (pool)) "the pool is reused while the app DB stays the same")
    (mt/with-dynamic-fn-redefs [mdb/unique-identifier (constantly (inc id))]
      (is (not (identical? ours (pool))) "another app DB gets a pool of its own"))
    (is (thrown? SQLException (.getConnection ^javax.sql.DataSource ours)) "the replaced pool is closed")
    (is (true? (system/stop! @#'lease/coordination-pool)) "the system can stop the current pool")))

(deftest coordination-pool-honours-app-db-restore-gate-test
  (let [coordinate (coordinate)
        ^ReentrantReadWriteLock lock (.lock (mdb/app-db))
        in-txn     (CountDownLatch. 1)
        locked     (CountDownLatch. 1)
        ;; Enter the transaction (and check out its main-pool connection) BEFORE the write lock is taken, so the
        ;; only thing left to block on is the coordination pool's own gate.
        done       (CountDownLatch. 1)
        attempt    (future
                     (try
                       (t2/with-transaction [_conn]
                         (.countDown in-txn)
                         (.await locked 5 TimeUnit/SECONDS)
                         (lease/try-acquire! coordinate))
                       (finally
                         (try
                           (delete-coordinate! coordinate)
                           (finally
                             (.countDown done))))))]
    (is (.await in-txn 5 TimeUnit/SECONDS))
    (.. lock writeLock lock)
    (.countDown locked)
    (try
      (is (= ::blocked (deref attempt 300 ::blocked))
          "a lifecycle operation on the coordination pool waits while the restore write lock is held")
      (.. lock writeLock unlock)
      (let [claim (deref attempt 5000 ::blocked)]
        (is (=? {:owner string?} claim) "and proceeds once it is released"))
      (finally
        (when (.isWriteLockedByCurrentThread lock)
          (.. lock writeLock unlock))
        ;; The worker owns cleanup, so a late acquisition cannot race a deletion on this thread.
        (when-not (.await done 10 TimeUnit/SECONDS)
          (future-cancel attempt)
          (is (.await done 5 TimeUnit/SECONDS) "restore-gate worker exits and cleans up after cancellation"))))))

(deftest interrupted-release-preserves-interrupt-and-removes-lease-test
  (let [coordinate (coordinate)
        claim      (lease/try-acquire! coordinate)]
    (try
      (.interrupt (Thread/currentThread))
      (let [released?    (lease/release! claim)
            interrupted? (Thread/interrupted)]
        (is (true? released?))
        (is (true? interrupted?)))
      (is (not (t2/exists? :search_index_lease :engine (:engine coordinate)
                           :lang_code (:lang_code coordinate) :version (:version coordinate))))
      (finally
        (Thread/interrupted)
        (delete-coordinate! coordinate)))))

(deftest expired-during-acquisition-never-authorizes-body-test
  (let [coordinate (coordinate)
        old-time   (t/minus (t/offset-date-time) (t/hours 1))]
    (try
      (mt/with-dynamic-fn-redefs [search.db/lease-times (fn [& _] {:expires_at old-time, :now old-time})]
        (is (nil? (lease/try-acquire! coordinate))))
      (is (not (t2/exists? :search_index_lease :engine (:engine coordinate)
                           :lang_code (:lang_code coordinate) :version (:version coordinate))))
      (finally
        (delete-coordinate! coordinate)))))

(deftest release-retries-interruption-during-restore-wait-test
  (let [coordinate (coordinate)
        claim      (lease/try-acquire! coordinate)
        ^ReentrantReadWriteLock lock (:lock (mdb/app-db))
        interrupted (promise)
        worker-thread (promise)
        lifecycle (dynamic-redefs/original-fn #'lease/do-with-lifecycle-connection)]
    (.. lock writeLock lock)
    (mt/with-dynamic-fn-redefs [lease/do-with-lifecycle-connection
                                (fn [& args]
                                  (try
                                    (apply lifecycle args)
                                    (catch InterruptedException e
                                      (deliver interrupted true)
                                      (throw e))))]
      (let [worker (future
                     (deliver worker-thread (Thread/currentThread))
                     (try
                       (let [released? (lease/release! claim)]
                         {:interrupted? (Thread/interrupted), :released? released?})
                       (catch Exception e e)))]
        (try
          (let [thread (deref worker-thread 5000 nil)]
            (is (some? thread))
            (when thread
              (tu/poll-until 5000 (.hasQueuedThread lock thread))
              (.interrupt ^Thread thread)))
          (is (true? (deref interrupted 5000 false)) "interrupt occurred inside the lifecycle lock wait")
          (is (= ::waiting (deref worker 50 ::waiting)) "release retries while restore still owns the lock")
          (.. lock writeLock unlock)
          (is (= {:interrupted? true, :released? true} (deref worker 5000 ::timeout)))
          (is (not (t2/exists? :search_index_lease :engine (:engine coordinate)
                               :lang_code (:lang_code coordinate) :version (:version coordinate))))
          (finally
            (when (.isWriteLockedByCurrentThread lock)
              (.. lock writeLock unlock))
            (deref worker 5000 nil)
            (delete-coordinate! coordinate)))))))

(deftest explicit-reset-reports-lease-contention-test
  (mt/with-dynamic-fn-redefs [search.engine/active-engines (constantly [:search.engine/appdb])
                              search/with-engine-lease (fn [& _] {:acquired? false})]
    (is (nil? (search/init-index!)) "ordinary startup can reuse an index while another initializer works")
    (is (= {:engine :search.engine/appdb, :type ::search/index-busy}
           (ex-data (try
                      (search/init-index! :force-reset? true)
                      (catch Exception e e)))))))

(deftest explicit-reset-takes-the-app-db-engine-first-test
  (let [inits (atom [])
        init! (fn [busy & opts]
                (reset! inits [])
                (mt/with-dynamic-fn-redefs [search.engine/active-engines
                                            (constantly [:search.engine/semantic :search.engine/appdb])
                                            search/with-engine-lease
                                            (fn [engine _operation thunk]
                                              (if (= busy engine)
                                                {:acquired? false}
                                                {:acquired? true, :result (thunk)}))]
                  ;; with-redefs is required: init! is a multimethod, which with-dynamic-fn-redefs cannot proxy.
                  (with-redefs [search.engine/init! (fn [engine {:keys [force-reset?]}]
                                                      (swap! inits conj [engine (boolean force-reset?)])
                                                      nil)]
                    (try
                      (apply search/init-index! opts)
                      nil
                      (catch clojure.lang.ExceptionInfo e
                        (if (= ::search/index-busy (:type (ex-data e)))
                          (ex-data e)
                          (throw e)))))))]
    (testing "a busy app-DB engine stops the reset before any index is reset"
      (is (= {:engine :search.engine/appdb, :type ::search/index-busy}
             (init! :search.engine/appdb :force-reset? true)))
      (is (= [] @inits)))
    (testing "a busy semantic engine is found after the app-DB reset"
      (is (= {:engine :search.engine/semantic, :type ::search/index-busy}
             (init! :search.engine/semantic :force-reset? true)))
      (is (= [[:search.engine/appdb true]] @inits)))
    (testing "a reset with nothing busy resets both, the app-DB engine first"
      (is (nil? (init! nil :force-reset? true)))
      (is (= [[:search.engine/appdb true] [:search.engine/semantic true]] @inits)))
    (testing "an initialization without a reset keeps the active engines' order"
      (is (nil? (init! nil)))
      (is (= [[:search.engine/semantic false] [:search.engine/appdb false]] @inits)))))

(defn- find-lease-test-collection [collection-id]
  (some #(when (= collection-id (:id %)) %)
        (:data (mt/user-http-request :crowberto :get 200 "search"
                                     :q "lease baseline" :models ["collection"] :search_engine "appdb"))))

(deftest ^:synchronized live-lease-contention-and-staged-recovery-test
  (when (= :postgres (mdb/db-type))
    (let [handle (search.index/indexes-handle)
          sweep! (mt/original-fn #'search.index/delete-obsolete-tables!)]
      (mc/with-bindings {handle nil}
        (mt/with-dynamic-fn-redefs [search.engine/active-engines (constantly [:search.engine/appdb])
                                    search.index/delete-obsolete-tables!
                                    (fn []
                                      (is (not (Thread/holdsLock (mc/slot-lock handle)))
                                          "orphan cleanup leaves the index tracking lock available")
                                      (sweep!))]
          (let [collection-id (binding [search.ingestion/*disable-updates* true]
                                (t2/insert-returning-pk! :model/Collection
                                                         {:location "/", :name "lease baseline"}))]
            (search/init-index!)
            (is (some? (find-lease-test-collection collection-id)))
            (let [active-table (search.index/active-table)
                  {:keys [coordinate]} (search.index/rebuild-context active-table)
                  completed-at (search.db/active-index-completion coordinate)
                  claim (lease/try-acquire! (lease/coordinates :search.engine/appdb))]
              (try
                (is (some? claim))
                (is (= "search-index-busy"
                       (:error-code (u/with-timeout (u/seconds->ms 15)
                                      (mt/user-http-request :crowberto :post 409 "search/re-init")))))
                (is (= completed-at (search.db/active-index-completion coordinate)))
                (finally
                  (when claim
                    (lease/release! claim))))
              (let [activate! (mt/original-fn #'search.index/activate-table!)]
                (mt/with-dynamic-fn-redefs [search.index/activate-table!
                                            (fn [rebuild]
                                              (is (= active-table (search.index/active-table)))
                                              (is (some? (find-lease-test-collection collection-id)))
                                              (activate! rebuild))]
                  (is (map? @(search/reindex! {:async? false})))))
              (is (not= active-table (search.index/active-table)))
              (is (t/before? completed-at (search.db/active-index-completion coordinate)))
              (is (some? (find-lease-test-collection collection-id))))))))))

(deftest ^:synchronized first-build-serves-searches-before-it-completes-test
  (when (search.engine/supported-engine? :search.engine/appdb)
    (let [handle (search.index/indexes-handle)]
      (binding [search.spec/*testing-only-index-version-hash* (str (random-uuid))]
        (mc/with-bindings {handle nil}
          (mt/with-dynamic-fn-redefs [search.engine/active-engines (constantly [:search.engine/appdb])]
            (let [version       (search.index/index-version)
                  title         "First build fixture"
                  collection-id (binding [search.ingestion/*disable-updates* true]
                                  (t2/insert-returning-pk! :model/Collection {:location "/", :name title}))]
              (try
                (with-redefs [specialization/table-complete? (constantly false)]
                  (is (thrown-with-msg? Exception #"could not be activated" (search/init-index!))))
                (is (nil? (search.index/active-table)) "a table without its indexes is not activated")
                (let [found       (fn []
                                    (let [response (mt/user-http-request :crowberto :get 200 "search"
                                                                         :q title :models ["collection"]
                                                                         :search_engine "appdb")]
                                      (is (= "search.engine/appdb" (:engine response)))
                                      (mapv :id (:data response))))
                      documents   (mt/original-fn #'search.ingestion/searchable-documents)
                      ;; writes every document, then fails because too many others were left out
                      fail-build! (fn [on-start]
                                    (mt/with-dynamic-fn-redefs [search.ingestion/searchable-documents
                                                                (fn [build-failures]
                                                                  (on-start)
                                                                  (vswap! build-failures + 1000000)
                                                                  (documents))]
                                      (is (thrown-with-msg? Exception #"left out too many" (search/init-index!)))))
                      completion  #(search.db/active-index-completion
                                    (:coordinate (search.index/rebuild-context (search.index/active-table))))]
                  (testing "searches succeed while the first build runs"
                    (fail-build! #(is (= [] (found)))))
                  (let [partial-index (search.index/active-table)]
                    (testing "a failed first build leaves a partial index that serves searches"
                      (is (some? partial-index))
                      (is (nil? (completion)))
                      (is (= [collection-id] (found))))
                    (testing "a later failed build does not replace it"
                      (fail-build! #(is (some? (#'search.index/pending-table))))
                      (is (= partial-index (search.index/active-table)))
                      (is (= [collection-id] (found))))
                    (testing "the next successful build does"
                      (let [abandoned (#'search.index/pending-table)]
                        (is (some? abandoned))
                        (search/init-index!)
                        (is (not (search.index/exists? abandoned))))
                      (is (not= partial-index (search.index/active-table)))
                      (is (some? (completion)))
                      (is (= [collection-id] (found))))))
                (finally
                  (binding [search.ingestion/*disable-updates* true]
                    (t2/delete! :model/Collection :id collection-id))
                  (search-index-metadata/delete-search-index-metadata-for-version! version)
                  (search.index/delete-obsolete-tables!))))))))))

(defn- do-with-built-index!
  "Build an app DB search index of a version of its own, call `thunk`, and drop its tables."
  [thunk]
  (when (search.engine/supported-engine? :search.engine/appdb)
    (binding [search.spec/*testing-only-index-version-hash* (str (random-uuid))]
      (mc/with-bindings {(search.index/indexes-handle)       nil
                         @#'search.index/late-initializations {}}
        (mt/with-dynamic-fn-redefs [search.engine/active-engines          (constantly [:search.engine/appdb])
                                    search.ingestion/searchable-documents (constantly [])]
          (let [version (search.index/index-version)]
            (try
              (search/init-index!)
              (thunk)
              (finally
                (search-index-metadata/delete-search-index-metadata-for-version! version)
                (search.index/delete-obsolete-tables!)))))))))

(deftest ^:synchronized leased-init-rebuilds-an-active-index-without-completion-test
  (do-with-built-index!
   (fn []
     (let [built                (search.index/active-table)
           {:keys [coordinate]} (search.index/rebuild-context built)]
       (search/init-index!)
       (is (= built (search.index/active-table)) "a complete index is kept")
       (mc/with-bindings {(search.index/indexes-handle) {mdb/default-worktree-id {:next-sync-at Long/MAX_VALUE}}}
         (search/init-index!)
         (is (= built (search.index/active-table)) "also when this node has yet to track it"))
       (t2/update! :search_index_metadata :index_name (name built) {:completed_at nil})
       (search/init-index!)
       (is (not= built (search.index/active-table)))
       (is (some? (search.db/active-index-completion coordinate)))))))

(deftest ^:synchronized untracked-active-index-serves-the-first-search-test
  (do-with-built-index!
   (fn []
     (let [built    (search.index/active-table)
           handle   (search.index/indexes-handle)
           requests (atom 0)
           locked   (promise)
           release  (promise)]
       (with-redefs [config/is-prod? true]
         (mt/with-dynamic-fn-redefs [search.index/request-late-init! (fn [] (swap! requests inc))]
           (mc/with-bindings {handle nil}
             (let [builder (future
                             (mc/with-slot-lock handle
                               (deliver locked true)
                               (deref release 10000 nil)))]
               (try
                 (is (true? (deref locked 5000 false)))
                 (is (= built (deref (future (search.index/do-with-active-table identity)) 5000 ::blocked))
                     "the search does not wait for a builder that holds the tracking lock")
                 (is (= 1 @requests) "the tracking state is synced in the background")
                 (mt/with-dynamic-fn-redefs [search.filter/search-context->applicable-models (constantly #{"card"})
                                             search.db/distinct-model-rows (fn [table & _] [{:model table}])]
                   (is (= #{built}
                          (deref (future (search.engine/model-set {:search-engine :search.engine/appdb}))
                                 5000 ::blocked))
                       "the available models come from the same table"))
                 (mt/with-dynamic-fn-redefs [search.db/index-row (constantly nil)]
                   (is (= {:type :missing-from-index :details {:active-table built}}
                          (deref (future (search.engine/diagnose {:search-engine :search.engine/appdb} "card" 1))
                                 5000 ::blocked))
                       "the debug endpoint explains the same table"))
                 (finally
                   (deliver release true)
                   (deref builder 5000 nil)))))))))))

(deftest ^:synchronized missing-inner-index-does-not-wait-for-the-tracking-lock-test
  (do-with-built-index!
   (fn []
     (let [_built  (search.index/active-table)
           locked  (promise)
           release (promise)
           builder (future
                     (mc/with-slot-lock (search.index/indexes-handle)
                       (deliver locked true)
                       (deref release 10000 nil)))
           search  (fn []
                     (try
                       (search.index/do-with-active-table
                        (fn [_] (throw (ex-info "Search Index not found." {:search/index-not-found? true}))))
                       (catch clojure.lang.ExceptionInfo e
                         (ex-message e))))]
       (try
         (is (true? (deref locked 5000 false)))
         (is (= "Search Index not found." (deref (future (search)) 5000 ::blocked)))
         (finally
           (deliver release true)
           (deref builder 5000 nil)))))))

(deftest ^:synchronized reusable-checks-the-locale-under-the-tracking-lock-test
  (do-with-built-index!
   (fn []
     (let [handle  (search.index/indexes-handle)
           locked? (atom [])]
       (mt/with-dynamic-fn-redefs [lease/assert-coordinate-current!
                                   (fn [] (swap! locked? conj (Thread/holdsLock (mc/slot-lock handle))))]
         (is (true? (search.index/reusable?)))
         (is (= [true] @locked?)))))))

(deftest ^:synchronized failed-activation-keeps-metadata-and-tracking-consistent-test
  (do-with-built-index!
   (fn []
     (let [built    (search.index/active-table)
           statuses (fn []
                      (t2/select-fn->fn (comp keyword :index_name) :status :model/SearchIndexMetadata
                                        :version (search.index/index-version)))
           activate-error (fn [table]
                            (try
                              (search.index/activate-table! (search.index/rebuild-context table))
                              (catch clojure.lang.ExceptionInfo e
                                (:type (ex-data e)))))]
       (testing "an activation that records no completion rolls back"
         (let [pending (search.index/maybe-create-pending!)]
           (mt/with-dynamic-fn-redefs [search.db/record-active-completion! (constantly 0)]
             (is (= ::search.index/destination-replaced (activate-error pending))))
           (is (= {built :active, pending :pending} (statuses)))
           (testing "and one whose pending row was removed meanwhile stops tracking its table"
             (mt/with-dynamic-fn-redefs [search.index/analyze-table!
                                         (fn [table]
                                           (t2/delete! :search_index_metadata :index_name (name table)))]
               (is (= ::search.index/destination-replaced (activate-error pending))))
             (is (= {built :active} (statuses)))
             (is (= [built nil] ((juxt :active :pending) (#'search.index/tracked)))))))))))

(deftest ^:synchronized late-initialization-waits-between-attempts-test
  (let [attempts (atom 0)
        clock    (atom 0)
        handle   @#'search.index/late-initializations
        idle?    (fn [] (every? some? (vals @handle)))
        request! (fn []
                   (#'search.index/request-late-init!)
                   (is (true? (u/poll {:thunk idle?, :done? true?, :timeout-ms 5000, :interval-ms 10})))
                   @attempts)]
    (mc/with-bindings {handle {}}
      (mt/with-dynamic-fn-redefs [search.index/now                  (fn [] @clock)
                                  search.index/sync-tracking-atoms! (fn []
                                                                      (swap! attempts inc)
                                                                      {:active :ready})]
        (is (= 1 (request!)))
        (swap! clock + @#'search.index/late-init-retry-ns -1)
        (is (= 1 (request!)) "too soon after the last attempt")
        (swap! clock + 2)
        (is (= 2 (request!)))))))

(deftest ^:synchronized missing-active-index-does-not-block-or-repeat-refresh-test
  (let [attempts (atom 0)
        entered  (promise)
        finished (promise)
        release  (promise)]
    (mc/with-bindings {(search.index/indexes-handle)     nil
                       @#'search.index/late-initializations {}}
      (with-redefs [config/is-prod? true]
        (mt/with-dynamic-fn-redefs [search.index/database-indexes (constantly {})
                                    search.db/active-index-name   (constantly nil)
                                    search.index/sync-tracking-atoms!
                                    (fn [& _]
                                      (swap! attempts inc)
                                      (deliver entered true)
                                      (deref release 10000 nil)
                                      (deliver finished true)
                                      {:active :ready})]
          (try
            (let [requests (doall
                            (repeatedly 5
                                        #(future
                                           (try
                                             (search.index/do-with-active-table identity)
                                             (catch Exception e
                                               (:search/index-not-found? (ex-data e)))))))]
              (is (true? (deref entered 5000 false)))
              (is (= (repeat 5 true) (mapv #(deref % 5000 ::blocked) requests)))
              (is (= 1 @attempts)))
            (finally
              (deliver release true)
              (deref finished 5000 nil))))))))

(deftest release-restore-wait-is-bounded-test
  (let [coordinate (coordinate)
        claim      (lease/try-acquire! coordinate)
        ^ReentrantReadWriteLock lock (:lock (mdb/app-db))]
    (.. lock writeLock lock)
    (let [worker (future
                   (try
                     (lease/release! claim)
                     (catch Exception e (:type (ex-data e)))))]
      (try
        (is (= ::lease/release-timeout (deref worker 10000 ::timeout)))
        (finally
          (.. lock writeLock unlock)
          (deref worker 5000 nil)
          (delete-coordinate! coordinate))))))

(deftest restore-waits-for-checked-out-lifecycle-operation-test
  (let [coordinate (coordinate)
        checked-out (promise)
        release-sql (promise)
        restore-started (promise)
        restore-entered (promise)
        real-times (dynamic-redefs/original-fn #'search.db/lease-times)
        lock ^ReentrantReadWriteLock (:lock (mdb/app-db))]
    (mt/with-dynamic-fn-redefs [search.db/lease-times (fn [& args]
                                                        (deliver checked-out true)
                                                        @release-sql
                                                        (apply real-times args))]
      (let [claim (future (lease/try-acquire! coordinate))]
        (try
          (is (true? (deref checked-out 5000 false)))
          (let [restore (future
                          (deliver restore-started true)
                          (.. lock writeLock lock)
                          (try (deliver restore-entered true)
                               (finally (.. lock writeLock unlock))))]
            (is (true? (deref restore-started 5000 false)))
            (is (= ::blocked (deref restore-entered 100 ::blocked)))
            (deliver release-sql true)
            (is (some? (deref claim 5000 nil)))
            (is (true? (deref restore-entered 5000 false)))
            @restore)
          (finally
            (deliver release-sql true)
            @claim
            (delete-coordinate! coordinate)))))))

(deftest running-rebuild-blocks-only-its-own-locale-test
  (let [english (coordinate)
        french  (assoc english :lang_code "fr")
        entered (promise)
        release (promise)
        counted (atom [])
        worker  (future
                  (lease/do-with-lease english (fn []
                                                 (deliver entered true)
                                                 (deref release 10000 nil))))]
    (try
      (is (true? (deref entered 5000 false)))
      (testing "a rebuild for a new site locale starts while the old locale's is still running"
        (is (= {:acquired? true, :result :done}
               (lease/do-with-lease french (constantly :done)))))
      (testing "a second rebuild for the same locale does not"
        (mt/with-dynamic-fn-redefs [analytics/inc! (fn [metric labels] (swap! counted conj [metric labels]))]
          (is (= {:acquired? false}
                 (lease/do-with-lease english (constantly :must-not-start)))))
        (testing "and is counted as busy once"
          (is (= [[:metabase-search/reindex-lease-events {:engine (:engine english), :event :busy}]]
                 @counted))))
      (finally
        (deliver release true)
        (deref worker 10000 nil)
        (run! delete-coordinate! [english french])))))

(deftest deadline-after-acquisition-removes-lease-test
  (doseq [interrupt-verification? [false true]]
    (let [coordinate (coordinate)
          body-ran?  (atom false)
          verify     (mt/original-fn #'search.db/live-lease?)]
      (try
        (mt/with-dynamic-fn-redefs [search.deadline/report! (fn [& _])
                                    search.db/live-lease? (fn [& args]
                                                            (let [live? (apply verify args)]
                                                              (#'search.deadline/expire! search.deadline/*run-context*)
                                                              (when interrupt-verification?
                                                                (throw (InterruptedException.)))
                                                              live?))]
          (is (= ::search.deadline/exceeded
                 (try
                   (lease/do-with-lease coordinate #(reset! body-ran? true))
                   (catch Exception e (:type (ex-data e)))))))
        (is (false? @body-ran?))
        (is (not (lease-row? coordinate)))
        (finally
          (delete-coordinate! coordinate))))))

(deftest heartbeat-stops-at-deadline-without-recording-lease-loss-test
  (let [events (atom [])
        lost?  (atom false)]
    (binding [search.deadline/*run-context* {:state (atom :timed-out)}]
      (mt/with-dynamic-fn-redefs [lease/record-event! (fn [_ event] (swap! events conj event))]
        (#'lease/heartbeat-loop! {:claim                 {:engine "appdb", :lease-duration (java.time.Duration/ofMinutes 10)}
                                  :last-renewal-start-ns (atom (System/nanoTime))
                                  :lost?                 lost?}
                                 (promise) 0)))
    (is (empty? @events))
    (is (false? @lost?))))

(deftest deadline-before-commit-rolls-back-and-releases-lease-test
  (let [coordinate  (coordinate)
        setting-key (str "search-deadline-" (random-uuid))]
    (try
      (t2/insert! :setting {:key setting-key, :value "before"})
      (mt/with-dynamic-fn-redefs [search.deadline/report! (fn [& _])]
        (is (= ::search.deadline/exceeded
               (:type
                (ex-data
                 (try
                   (lease/do-with-lease
                    coordinate
                    #(lease/do-with-mutation-connection
                      (fn [conn]
                        (t2/update! :conn conn :setting :key setting-key {:value "after"})
                        (#'search.deadline/expire! search.deadline/*run-context*))))
                   (catch Exception e e)))))))
      (is (= "before" (t2/select-one-fn :value :setting :key setting-key)))
      (is (not (lease-row? coordinate)))
      (finally
        (t2/delete! :setting :key setting-key)
        (delete-coordinate! coordinate)))))

(deftest deadline-during-release-waits-for-restore-and-removes-lease-test
  (let [coordinate                   (coordinate)
        ^ReentrantReadWriteLock lock (:lock (mdb/app-db))
        body-entered                 (promise)
        body-return                  (promise)]
    (mt/with-dynamic-fn-redefs [search.deadline/report! (fn [& _])]
      (let [worker (future
                     (try
                       (lease/do-with-lease coordinate
                                            #(do
                                               (deliver body-entered search.deadline/*run-context*)
                                               @body-return))
                       (catch Exception e (:type (ex-data e)))))]
        (try
          (let [context (deref body-entered 5000 nil)]
            (is (some? context))
            (when context
              (.. lock writeLock lock)
              (deliver body-return true)
              (tu/poll-until 5000 (.hasQueuedThread lock (:worker context)))
              (#'search.deadline/expire! context)
              (is (= ::waiting (deref worker 50 ::waiting))
                  "the timer cannot interrupt cleanup out of its restore-gate wait")
              (.. lock writeLock unlock)
              (is (= ::search.deadline/exceeded (deref worker 5000 ::timeout)))
              (is (not (lease-row? coordinate)))))
          (finally
            (deliver body-return true)
            (when (.isWriteLockedByCurrentThread lock)
              (.. lock writeLock unlock))
            (deref worker 10000 nil)
            (delete-coordinate! coordinate)))))))

(deftest deadline-retains-admission-until-heartbeat-exits-test
  (let [coordinate (coordinate)
        entered    (promise)
        release    (promise)
        run        (promise)]
    (mt/with-dynamic-fn-redefs [search.deadline/report! (fn [& _])
                                lease/heartbeat-loop! (fn [& _]
                                                        (deliver entered true)
                                                        @release)]
      (let [worker (future
                     (try
                       (lease/do-with-lease coordinate #(deliver run search.deadline/*run-context*))
                       (catch Exception e (:type (ex-data e)))))]
        (try
          (is (true? (deref entered 5000 false)))
          (let [context (deref run 5000 nil)]
            (is (some? context))
            (when context (#'search.deadline/expire! context)))
          (is (= ::waiting (deref worker 50 ::waiting)) "worker joins the still-running heartbeat")
          (is (= {:acquired? false} (lease/do-with-lease coordinate (constantly :must-not-start))))
          (finally
            (deliver release true)))
        (is (= ::search.deadline/exceeded (deref worker 5000 ::timeout)))
        (is (=? {:acquired? true} (lease/do-with-lease coordinate (constantly :next))))))))

(deftest ^:synchronized busy-reindex-leaves-worktree-builds-to-the-running-rebuild-test
  (let [requests (atom [])]
    (with-redefs [search.engine/reindex! (fn [& _] {"card" 1})]
      (mt/with-dynamic-fn-redefs [search.engine/active-engines          (constantly [:search.engine/appdb])
                                  search.worktree/request-index-builds! (fn [& args] (swap! requests conj args))]
        (testing "while another rebuild holds the lease, the reindex requests no worktree builds"
          (let [claim (lease/try-acquire! (lease/coordinates :search.engine/appdb))]
            (try
              (is (some? claim))
              (is (nil? @(search/reindex! {:async? false})))
              (is (= [] @requests))
              (finally
                (lease/release! claim)))))
        (testing "a reindex that holds the lease requests them"
          (is (= {"card" 1} @(search/reindex! {:async? false})))
          (is (= [[{:rebuild? true}]] @requests)))))))
