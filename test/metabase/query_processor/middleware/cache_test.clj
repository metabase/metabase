(ns metabase.query-processor.middleware.cache-test
  "Tests for the Query Processor cache."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.middleware.cache-test]}}}}}}
  (:require
   [buddy.core.codecs :as codecs]
   [clojure.core.async :as a]
   [clojure.data.csv :as csv]
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.app-db.core :as mdb]
   [metabase.cache.core]
   [metabase.cache.models.cache-config :as cache-config]
   [metabase.driver :as driver]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util :as lib.tu]
   [metabase.permissions.core :as perms]
   [metabase.queries.models.query :as query]
   [metabase.query-processor.middleware.add-remaps :as qp.add-remaps]
   [metabase.query-processor.middleware.cache :as cache]
   [metabase.query-processor.middleware.cache-backend.db :as backend.db]
   [metabase.query-processor.middleware.cache-backend.interface :as i]
   [metabase.query-processor.middleware.cache.impl :as impl]
   [metabase.query-processor.middleware.process-userland-query :as process-userland-query]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.query-processor.reducible :as qp.reducible]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.streaming :as qp.streaming]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.query-processor.util :as qp.util]
   [metabase.request.core :as request]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.test.initialize :as initialize]
   [metabase.test.util :as tu]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.warehouse-schema.workspace-copy-test-util :refer [with-copy-worktrees]]
   [pretty.core :as pretty]
   [toucan2.core :as t2])
  (:import
   (java.time ZonedDateTime)))

(set! *warn-on-reflection* true)

;; one-time DB init; a :once fixture runs before any tests, parallel or not
#_{:clj-kondo/ignore [:metabase/validate-deftest]}
(use-fixtures :once (fn [thunk]
                      (initialize/initialize-if-needed! :db)
                      (thunk)))

(def ^:private ^:dynamic *save-chan*
  "Gets a message whenever results are saved to the test backend, or if the reducing function stops serializing results
  because of an Exception or if the byte threshold is passed."
  nil)

(def ^:private ^:dynamic *purge-chan*
  "Gets a message whenever old entries are purged from the test backend."
  nil)

(defn- test-backend
  "In in-memory cache backend implementation."
  [save-chan purge-chan]
  (let [store  (atom nil)
        leases (atom {})]
    (reify
      pretty/PrettyPrintable
      (pretty [_]
        (str "\n"
             (u/pprint-to-str 'blue
                              (for [[hash {:keys [created]}] @store]
                                [hash (u/format-nanoseconds (.getNano (t/duration created (t/instant))))]))))

      i/CacheBackend

      (cached-results [this query-hash respond]
        (let [hex-hash (codecs/bytes->hex query-hash)]
          (log/tracef "Fetch results for %s store: %s" hex-hash (pretty/pretty this))
          (if-let [{:keys [^bytes results created]} (get @store hex-hash)]
            (with-open [is (java.io.ByteArrayInputStream. results)]
              (respond is created))
            (respond nil nil))))

      (save-results! [this query-hash results]
        (let [hex-hash (codecs/bytes->hex query-hash)]
          (swap! store assoc hex-hash {:results results
                                       :created (t/instant)})
          (swap! leases dissoc hex-hash) ; release the refresh lease now that fresh results are stored
          (log/tracef "Save results for %s --> store: %s" hex-hash (pretty/pretty this)))
        (a/>!! save-chan results))

      (purge-old-entries! [this max-age-seconds]
        (swap! store (fn [store]
                       (into {} (filter (fn [[_ {:keys [created]}]]
                                          (t/after? created (t/minus (t/instant) (t/seconds max-age-seconds))))
                                        store))))
        (log/tracef "Purge old entries --> store: %s" (pretty/pretty this))
        (a/>!! purge-chan ::purge))

      (delete-entry! [this query-hash]
        (let [hex-hash (codecs/bytes->hex query-hash)]
          (swap! store dissoc hex-hash)
          (swap! leases dissoc hex-hash)
          (log/tracef "Delete entry for %s --> store: %s" hex-hash (pretty/pretty this))))

      (try-acquire-refresh-lease! [_this query-hash lease-ms]
        (let [hex-hash (codecs/bytes->hex query-hash)
              now      (t/instant)
              won      (volatile! false)]
          (swap! leases (fn [ls]
                          (let [held (get ls hex-hash)]
                            (if (or (nil? held) (t/before? held now))
                              (do (vreset! won true)
                                  (assoc ls hex-hash (t/plus now (t/millis lease-ms))))
                              ls))))
          @won)))))

(defn do-with-mock-cache! [f]
  (mt/with-open-channels [save-chan  (a/chan 10)
                          purge-chan (a/chan 10)]
    (mt/with-temporary-setting-values [query-caching-max-ttl     60
                                       synchronous-batch-updates true]
      (binding [cache/*backend* (test-backend save-chan purge-chan)
                *save-chan*     save-chan
                *purge-chan*    purge-chan]
        (let [orig (mt/original-fn #'cache/serialized-bytes)]
          (mt/with-dynamic-fn-redefs [cache/serialized-bytes (fn []
                                                               ;; if `save-results!` isn't going to get called because `*result-fn*`
                                                               ;; throws an Exception, catch it and send it to `save-chan` so it still
                                                               ;; gets a result and tests can finish
                                                               (try
                                                                 (orig)
                                                                 (catch Throwable e
                                                                   (a/>!! save-chan e)
                                                                   (throw e))))]
            (f {:save-chan save-chan, :purge-chan purge-chan})))))))

(defmacro with-mock-cache! [[& bindings] & body]
  `(do-with-mock-cache! (fn [{:keys [~@bindings]}] ~@body)))

(def ^:private ^:dynamic ^Long *query-execution-delay-ms* 10)

(def ^:private ^:dynamic *query-caching-min-ttl*
  "Set this to zero to prevent flakes - we don't want a query to slip under the wire here."
  0)

(defn ^:private ttl-strategy []
  {:type             :ttl
   :multiplier       60
   :avg-execution-ms 1000
   :min_duration_ms  *query-caching-min-ttl*})

(defn- test-query [query-kvs]
  (merge {:cache-strategy (ttl-strategy)
          :lib/type       :mbql/query
          :database       1
          :stages         [{:lib/type :mbql.stage/mbql, :source-table 2}]}
         query-kvs))

(def ^:private ^:dynamic *rows*
  "Rows the mock query execution returns. Bind to `[]` to exercise the empty-result path."
  [[:toucan      71]
   [:bald-eagle  92]
   [:hummingbird 11]
   [:owl         10]
   [:chicken     69]
   [:robin       96]
   [:osprey      72]
   [:flamingo    70]])

(defn- run-query* [& {:as query-kvs}]
  ;; clear out stale values in save/purge channels
  (while (a/poll! *save-chan*))
  (while (a/poll! *purge-chan*))
  (let [qp       (cache/maybe-return-cached-results qp.pipeline/*run*)
        metadata {}
        rows     *rows*
        query    (test-query query-kvs)]
    (binding [driver.settings/*query-timeout-ms* 2000
              qp.pipeline/*execute*             (fn [_driver _query respond]
                                                  (Thread/sleep *query-execution-delay-ms*)
                                                  (respond metadata rows))]
      (driver/with-driver :h2
        (-> (qp query qp.reducible/default-rff)
            (assoc :data {}))))))

(defn- run-query [& args]
  (let [result (apply run-query* args)]
    (is (partial= {:status :completed}
                  result))
    (if (:cached (:cache/details result))
      :cached
      :not-cached)))

(defn- cacheable? [& {:as query-kvs}]
  (boolean (#'cache/is-cacheable? (merge {:cache-strategy (ttl-strategy), :query :abc} query-kvs))))

(deftest is-cacheable-test
  (testing "something is-cacheable? if it includes `:cache-strategy` and it is not `:nocache`"
    (with-mock-cache! []
      (doseq [[cache-strategy expected] {(ttl-strategy)   true
                                         {:type :nocache} false
                                         nil              false}]
        (testing (format "cache strategy = %s" (pr-str cache-strategy))
          (is (= expected
                 (boolean (#'cache/is-cacheable? {:cache-strategy cache-strategy})))))))))

(deftest empty-cache-test
  (testing "if there's nothing in the cache, cached results should *not* be returned"
    (with-mock-cache! []
      (is (= :not-cached
             (run-query))))))

(deftest return-cached-results-test
  (testing "if we run the query twice, the second run should return cached results"
    (with-mock-cache! [save-chan]
      (is (true?
           (cacheable?)))
      (run-query)
      (mt/wait-for-result save-chan)
      (is (= :cached
             (run-query))))))

(deftest cache-empty-results-test
  (testing "a query that returns no rows is still cached, so a slow empty result isn't re-run at full cost every time"
    (with-mock-cache! [save-chan]
      (binding [*rows* []]
        (is (= :not-cached
               (run-query)))
        (mt/wait-for-result save-chan)
        (is (= :cached
               (run-query)))))))

(deftest expired-results-test
  (testing "If cached resutls are past their TTL, the cached results shouldn't be returned"
    (with-mock-cache! [save-chan]
      (run-query :cache-strategy (assoc (ttl-strategy) :multiplier 0.1))
      (mt/wait-for-result save-chan)
      (Thread/sleep 200)
      (is (= :not-cached
             (run-query :cache-strategy (assoc (ttl-strategy) :multiplier 0.1)))))))

(deftest refresh-lease-test
  (testing "try-acquire-refresh-lease! (the db backend) elects a single refresher across processes via a conditional UPDATE"
    ;; the db cache backend reads real :model/QueryCache rows; metadata providers don't model it
    #_{:clj-kondo/ignore [:discouraged-var]}
    (mt/with-temp [:model/QueryCache {query-hash :query_hash} {:query_hash (byte-array (range 32))
                                                               :results    (byte-array [0])
                                                               :updated_at (t/offset-date-time)}]
      (testing "the first caller wins the lease"
        (is (true? (backend.db/try-acquire-refresh-lease! query-hash (u/minutes->ms 5)))))
      (testing "a concurrent caller loses while the lease is still held"
        (is (false? (backend.db/try-acquire-refresh-lease! query-hash (u/minutes->ms 5)))))
      (testing "an abandoned lease (older than the caller's tolerance) can be taken over"
        (is (true? (backend.db/try-acquire-refresh-lease! query-hash -1)))))))

(deftest refresh-lease-does-not-bump-updated-at-test
  (testing (str "try-acquire-refresh-lease! must not touch updated_at (regression for #76856). "
                "updated_at means 'when the results blob was last written' -- freshness, purging, and the EE refresh "
                "scheduler all read it that way. Bumping it on lease claim makes a crashed refresh look freshly "
                "written, so the stale row is treated as fresh for a full additional cache window.")
    ;; the db cache backend reads real :model/QueryCache rows; metadata providers don't model it
    #_{:clj-kondo/ignore [:discouraged-var]}
    (let [original-updated-at (t/offset-date-time "2020-01-01T00:00Z")]
      (mt/with-temp [:model/QueryCache {query-hash :query_hash} {:query_hash (byte-array (range 32))
                                                                 :results    (byte-array [0])
                                                                 :updated_at original-updated-at}]
        (is (true? (backend.db/try-acquire-refresh-lease! query-hash (u/minutes->ms 5))))
        (let [{:keys [updated_at refresh_started_at]}
              (t2/select-one :model/QueryCache :query_hash query-hash)]
          (testing "the lease was claimed"
            (is (some? refresh_started_at)))
          (testing "updated_at was left alone -- results have not actually been rewritten yet"
            (is (= (t/instant original-updated-at) (t/instant updated_at)))))))))

(deftest delete-entry-test
  (testing "delete-entry! (the db backend) removes the cache entry, and with it any held refresh lease"
    ;; the db cache backend reads real :model/QueryCache rows; metadata providers don't model it
    #_{:clj-kondo/ignore [:discouraged-var]}
    (mt/with-temp [:model/QueryCache {query-hash :query_hash} {:query_hash (byte-array (range 32))
                                                               :results    (byte-array [0])
                                                               :updated_at (t/offset-date-time)}]
      (is (true? (backend.db/try-acquire-refresh-lease! query-hash (u/minutes->ms 5))))
      (backend.db/delete-entry! query-hash)
      (is (nil? (t2/select-one :model/QueryCache :query_hash query-hash))))))

(deftest failed-refresh-deletes-outdated-entry-test
  (testing "a refresh that fails to save (e.g. results exceed query-caching-max-kb) deletes the outdated entry
            instead of leaving it to be served to later requests"
    (with-mock-cache! [save-chan]
      (run-query)
      (mt/wait-for-result save-chan)
      (is (= :cached
             (run-query)))
      (mt/with-temporary-setting-values [query-caching-max-kb 0]
        (run-query :middleware {:ignore-cached-results? true})
        (mt/wait-for-result save-chan))
      (testing "the still-fresh-but-outdated entry is gone, so a normal load recomputes"
        (is (= :not-cached
               (run-query)))))))

(deftest failed-refresh-releases-refresh-lease-test
  (testing "when the lease winner's refresh fails to save, the expired entry is deleted so other processes recompute
            instead of serving it stale for the rest of the lease window"
    (with-mock-cache! [save-chan]
      (let [strategy (assoc (ttl-strategy) :multiplier 0.1)]
        (run-query :cache-strategy strategy)
        (mt/wait-for-result save-chan)
        (Thread/sleep 200)
        (mt/with-temporary-setting-values [query-caching-max-kb 0]
          (testing "this run wins the refresh lease, recomputes, and fails to save"
            (is (= :not-cached
                   (run-query :cache-strategy strategy))))
          (mt/wait-for-result save-chan)
          (testing "the next request recomputes rather than being served the stale entry"
            (is (= :not-cached
                   (run-query :cache-strategy strategy)))))))))

(deftest cancellation-mid-flight-does-not-throw-assertion-test
  (testing (str "a cache-miss query canceled between the driver's respond callback and the reducer "
                "returns nil silently #66655.")
    (with-mock-cache! []
      (let [qp (cache/maybe-return-cached-results qp.pipeline/*run*)]
        (binding [driver.settings/*query-timeout-ms* 2000
                  qp.pipeline/*canceled-chan*        (a/promise-chan)
                  qp.pipeline/*execute*              (fn [_driver _query respond]
                                                       (a/>!! qp.pipeline/*canceled-chan* ::test-cancel)
                                                       (respond {} [[:toucan 1]]))]
          (driver/with-driver :h2
            (is (nil? (qp (test-query {}) qp.reducible/default-rff)))))))))

(deftest not-eligible-refresh-deletes-outdated-entry-test
  (testing "when the lease winner's rerun is no longer cache-eligible (ran under min_duration_ms), the expired entry
            is deleted so other processes recompute instead of serving it stale for the rest of the lease window"
    (with-mock-cache! [save-chan]
      (run-query :cache-strategy (assoc (ttl-strategy) :multiplier 0.1))
      (mt/wait-for-result save-chan)
      (Thread/sleep 200)
      (binding [*query-caching-min-ttl* 1000]
        (let [strategy (assoc (ttl-strategy) :multiplier 0.1)]
          (testing "this run wins the refresh lease, recomputes, and doesn't save (query is now too fast)"
            (is (= :not-cached
                   (run-query :cache-strategy strategy))))
          (testing "the next request recomputes rather than being served the stale entry"
            (is (= :not-cached
                   (run-query :cache-strategy strategy)))))))))

(deftest stale-while-revalidate-test
  (testing "an expired entry whose refresh lease is already held by another process is served stale instead of
            recomputed, so concurrent requests don't stampede the data warehouse"
    (with-mock-cache! [save-chan]
      (let [strategy   (assoc (ttl-strategy) :multiplier 0.1)
            query-hash (qp.util/query-hash (test-query {:cache-strategy strategy}))]
        (run-query :cache-strategy strategy)
        (mt/wait-for-result save-chan)
        (Thread/sleep 200)
        (is (true? (i/try-acquire-refresh-lease! cache/*backend* query-hash 600000)))
        (is (= :cached
               (run-query :cache-strategy strategy)))))))

(deftest early-refresh-test
  ;; (ttl-strategy) TTL = :multiplier 60 * :avg-execution-ms 1000 = 60 seconds, so the default 10% ratio puts the
  ;; refresh zone in the last 6 seconds
  (let [t0 #t "2026-01-01T00:00:00Z[UTC]"]
    (testing "an entry with most of its window left is served, not refreshed"
      (with-mock-cache! [save-chan]
        (mt/with-clock t0
          (run-query)
          (mt/wait-for-result save-chan))
        (mt/with-clock (t/plus t0 (t/seconds 30))
          (is (= :cached
                 (run-query))))))
    (testing "an entry inside the last tenth of its window is refreshed before it can expire"
      (with-mock-cache! [save-chan]
        (mt/with-clock t0
          (run-query)
          (mt/wait-for-result save-chan))
        (mt/with-clock (t/plus t0 (t/seconds 57))
          (is (= :not-cached
                 (run-query))
              "the request that wins the lease recomputes rather than serving an entry about to expire")
          (mt/wait-for-result save-chan))))
    (testing "a request that loses the early-refresh lease is still served the (fresh) entry"
      (with-mock-cache! [save-chan]
        (let [query-hash (qp.util/query-hash (test-query nil))]
          (mt/with-clock t0
            (run-query)
            (mt/wait-for-result save-chan))
          (mt/with-clock (t/plus t0 (t/seconds 57))
            (is (true? (i/try-acquire-refresh-lease! cache/*backend* query-hash (u/minutes->ms 5))))
            (is (= :cached
                   (run-query))
                "only the lease winner pays for the early refresh")))))
    (testing "an entry written just after an explicit invalidation has its whole window left, not the sliver since
              the invalidation"
      (with-mock-cache! [save-chan]
        (let [strategy (assoc (ttl-strategy) :invalidated-at (t/offset-date-time t0))]
          (mt/with-clock (t/plus t0 (t/seconds 1))
            (run-query :cache-strategy strategy)
            (mt/wait-for-result save-chan))
          (mt/with-clock (t/plus t0 (t/seconds 31))
            (is (= :cached
                   (run-query :cache-strategy strategy)))))))
    (testing "early refreshing is off when the ratio is 0"
      (with-mock-cache! [save-chan]
        (mt/with-temporary-setting-values [query-caching-early-refresh-ratio 0.0]
          (mt/with-clock t0
            (run-query)
            (mt/wait-for-result save-chan))
          (mt/with-clock (t/plus t0 (t/seconds 57))
            (is (= :cached
                   (run-query)))))))))

(deftest stale-while-revalidate-staleness-is-bounded-test
  (testing "a lease loser is not served an entry that expired long before the refresh holding the lease started; past
            that bound it recomputes instead (#78339)"
    (with-mock-cache! [save-chan]
      ;; (ttl-strategy) TTL = :multiplier 60 * :avg-execution-ms 1000 = 60 seconds
      (let [t0         #t "2026-01-01T00:00:00Z[UTC]"
            query-hash (qp.util/query-hash (test-query nil))]
        (mt/with-clock t0
          (run-query)
          (mt/wait-for-result save-chan))
        (testing "the entry expired 30 days ago and another process just claimed the refresh lease"
          (mt/with-clock (t/plus t0 (t/days 30))
            (is (true? (i/try-acquire-refresh-lease! cache/*backend* query-hash (u/minutes->ms 5))))
            (is (= :not-cached
                   (run-query))
                "a 30-day-old entry is too stale to serve to the lease loser")))))))

(deftest stale-while-revalidate-within-lease-window-test
  (testing "a lease loser is still served an entry that only just expired, so concurrent requests don't stampede the
            warehouse while a refresh is in flight"
    (with-mock-cache! [save-chan]
      (let [t0         #t "2026-01-01T00:00:00Z[UTC]"
            query-hash (qp.util/query-hash (test-query nil))]
        (mt/with-clock t0
          (run-query)
          (mt/wait-for-result save-chan))
        (testing "the entry expired 1 second ago and another process holds the refresh lease"
          (mt/with-clock (t/plus t0 (t/seconds 61))
            (is (true? (i/try-acquire-refresh-lease! cache/*backend* query-hash (u/minutes->ms 5))))
            (is (= :cached
                   (run-query))
                "just-expired results are fine to serve while the refresh is in flight")))))))

(deftest ignore-valid-results-when-caching-is-disabled-test
  (testing "if caching is disabled then cache shouldn't be used even if there's something valid in there"
    (with-mock-cache! [save-chan]
      (run-query)
      (mt/wait-for-result save-chan)
      (is (= false
             (cacheable? {:cache-strategy nil})))
      (is (= :not-cached
             (run-query {:cache-strategy nil}))))))

(deftest cache-skip-warn-log-test
  (testing "when results are too large to cache, a WARN-level log is emitted (not just INFO)"
    (with-mock-cache! [save-chan]
      (mt/with-log-messages-for-level [messages [metabase.query-processor.middleware.cache.impl :warn]]
        (mt/with-temporary-setting-values [query-caching-max-kb 0]
          (run-query)
          (mt/wait-for-result save-chan))
        (is (some #(re-find #"(?i)too large" (str (:message %)))
                  (messages))
            "Expected a WARN-level log message when results exceed cache size limit")))))

(deftest max-kb-test
  (testing "check that `query-caching-max-kb` is respected and queries aren't cached if they're past the threshold"
    (with-mock-cache! [save-chan]
      (mt/with-temporary-setting-values [query-caching-max-kb 0]
        (run-query)
        (let [result (mt/wait-for-result save-chan)]
          (is (instance? clojure.lang.ExceptionInfo result))
          (is (= {:type ::impl/max-bytes}
                 (ex-data result))))
        (is (= :not-cached
               (run-query)))))))

(deftest max-ttl-test
  (testing (str "Check that `query-caching-max-ttl` is respected. Whenever a new query is cached the cache should "
                "evict any entries older that `query-caching-max-ttl`. Set max-ttl to 100 ms, run query `:abc`, "
                "then wait 200 ms, and run the query. This should trigger the cache flush for entries past "
                "`:max-ttl`; and the cached entry for `:abc` should be deleted. Running `:abc` a subsequent time "
                "should not return cached results")
    (with-mock-cache! [purge-chan]
      (mt/with-temporary-setting-values [query-caching-max-ttl 0.1]
        (run-query)
        (mt/wait-for-result purge-chan)
        (Thread/sleep 200)
        (run-query :stages [{:lib/type :mbql.stage/native, :native "SELECT abc;"}])
        (mt/wait-for-result purge-chan)
        (is (= :not-cached
               (run-query)))))))

(deftest ignore-cached-results-test
  (testing "check that :ignore-cached-results? in middleware is respected when returning results..."
    (with-mock-cache! [save-chan]
      (run-query :middleware {:ignore-cached-results? false})
      (mt/wait-for-result save-chan)
      (is (= :not-cached
             (run-query :middleware {:ignore-cached-results? true}))))))

(deftest ignore-cached-results-should-still-save-test
  (testing "...but if it's set those results should still be cached for next time."
    (with-mock-cache! [save-chan]
      (is (true? (cacheable?)))
      (run-query :middleware {:ignore-cached-results? true})
      (mt/wait-for-result save-chan)
      (is (= :cached (run-query))))))

(deftest min-ttl-test
  (testing "if the cache takes less than the min TTL to execute, it shouldn't be cached"
    (with-mock-cache! [save-chan]
      (binding [*query-caching-min-ttl* 1000]
        (run-query)
        (is (= :metabase.test.util.async/timed-out
               (mt/wait-for-result save-chan)))
        (is (= :not-cached
               (run-query))))))
  (testing "...but if it takes *longer* than the min TTL, it should be cached"
    (with-mock-cache! [save-chan]
      (binding [*query-caching-min-ttl* 0.1]
        (run-query)
        (mt/wait-for-result save-chan)
        (is (= :cached
               (run-query)))))))

(deftest min-duration-honored-from-stored-config-test
  (testing (str "a fast query is not cached when a stored `:ttl` config sets `min_duration_ms` above its runtime "
                "(regression for #78340)")
    (mt/with-model-cleanup [:model/CacheConfig]
      (cache-config/save-cache-config! {:model    "root"
                                        :model_id 0
                                        :strategy {:type :ttl :multiplier 60 :min_duration_ms 20000}})
      (with-mock-cache! [save-chan]
        (let [strategy (-> (cache-config/root-strategy)
                           cache-config/row->config
                           :strategy
                           (assoc :avg-execution-ms 1000))]
          (run-query :cache-strategy strategy)
          (is (= :metabase.test.util.async/timed-out
                 (mt/wait-for-result save-chan)))
          (is (= :not-cached
                 (run-query :cache-strategy strategy))))))))

(deftest invalid-cache-entry-test
  (testing "We should handle invalid cache entries gracefully"
    (with-mock-cache! [save-chan]
      (run-query)
      (mt/wait-for-result save-chan)
      (let [query-hash (qp.util/query-hash (test-query nil))]
        (testing "Cached results should exist"
          (is (true?
               (i/cached-results cache/*backend* query-hash
                                 (fn [is _updated-at] (some? is))))))
        (i/save-results! cache/*backend* query-hash (byte-array [0 0 0]))
        (testing "Invalid cache entry should be handled gracefully"
          (is (= :not-cached
                 (run-query))))))))

(deftest metadata-test
  (testing "Verify that correct metadata about caching such as `:updated_at` and `:cached` come back with cached results"
    (with-mock-cache! [save-chan]
      (mt/with-clock #t "2020-02-19T02:31:07.798Z[UTC]"
        (run-query)
        (mt/wait-for-result save-chan)
        (let [result (run-query*)]
          (is (=? {:data          {}
                   :cache/details {:cached     true
                                   :updated_at #t "2020-02-19T02:31:07.798Z[UTC]"
                                   :hash some?}
                   :row_count     8
                   :status        :completed}
                  result)))))))

(deftest ^:mb/driver-tests array-query-can-be-cached-test
  (mt/test-drivers (disj (mt/normal-drivers-with-feature :test/arrays)
                         ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
                         #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
                         :sqlite) ;; Disabling until issue #57301 is resolved
    (with-mock-cache! [save-chan]
      (mt/with-temporary-setting-values [enable-query-caching true]
        (mt/with-clock #t "2025-02-06T00:00:00.000Z[UTC]"
          (let [query           (mt/native-query {:query (tx/native-array-query driver/*driver*)})
                query           (assoc query :cache-strategy (ttl-strategy))
                original-result (qp/process-query query)
                ;; clear any existing values in the `save-chan`
                _               (while (a/poll! save-chan))
                _               (mt/wait-for-result save-chan)
                cached-result   (qp/process-query query)]
            (is (=? {:cache/details {:stored true
                                     :hash   some?}
                     :row_count     1
                     :status        :completed}
                    original-result))
            (is (=? {:cache/details {:cached     true
                                     :updated_at #t "2025-02-06T00:00:00.000Z[UTC]"
                                     :hash       some?}
                     :row_count     1
                     :status        :completed}
                    cached-result))
            (is (= (seq (-> original-result :cache/details :hash))
                   (seq (-> cached-result :cache/details :hash))))
            (is (= (dissoc original-result :cache/details)
                   (dissoc cached-result :cache/details)))))))))

(deftest ^:mb/driver-tests postgres-domain-can-be-cached-test
  ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
  #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
  (mt/test-driver :postgres
    (mt/dataset (mt/dataset-definition
                 "domain_dataset"
                 [["placeholder"
                   [{:field-name "foo", :base-type :type/Integer}]
                   [[1]]]])
      (let [spec (sql-jdbc.conn/connection-details->spec :postgres (:details (mt/db)))
            dom-name (str "dom_" (mt/random-name))]
        (jdbc/execute! spec [(format "CREATE DOMAIN %s AS text CHECK (VALUE <> '')" dom-name)])
        (with-mock-cache! [save-chan]
          (mt/with-temporary-setting-values [enable-query-caching true]
            (mt/with-clock #t "2025-02-06T00:00:00.000Z[UTC]"
              (let [query           (mt/native-query {:query (format "SELECT 'foo'::%s;" dom-name)})
                    query           (assoc query :cache-strategy (ttl-strategy))
                    original-result (qp/process-query query)
                    ;; clear any existing values in the `save-chan`
                    _               (while (a/poll! save-chan))
                    _               (mt/wait-for-result save-chan)
                    cached-result   (qp/process-query query)]
                (is (= [["foo"]]
                       (mt/rows original-result)))
                (is (= [["foo"]]
                       (mt/rows cached-result)))
                (is (=? {:cache/details {:stored true
                                         :hash   some?}
                         :row_count     1
                         :status        :completed}
                        original-result))
                (is (=? {:cache/details {:cached     true
                                         :updated_at #t "2025-02-06T00:00:00.000Z[UTC]"
                                         :hash       some?}
                         :row_count     1
                         :status        :completed}
                        cached-result))
                (is (= (seq (-> original-result :cache/details :hash))
                       (seq (-> cached-result :cache/details :hash))))
                (is (= (dissoc original-result :cache/details)
                       (dissoc cached-result :cache/details)))))))))))

(deftest e2e-test
  (testing "Test that the caching middleware actually working in the context of the entire QP"
    (doseq [query [(mt/mbql-query venues {:order-by [[:asc $id]], :limit 5})
                   (mt/native-query {:query "SELECT * FROM VENUES ORDER BY ID ASC LIMIT 5;"})]]
      (with-mock-cache! [save-chan]
        (let [query (assoc query :cache-strategy (ttl-strategy))]
          (testing (format "query = %s" (pr-str query))
            (is (true?
                 (boolean (#'cache/is-cacheable? query)))
                "Query should be cacheable")
            (mt/with-clock #t "2020-02-19T04:44:26.056Z[UTC]"
              (let [original-result (qp/process-query query)
                    ;; clear any existing values in the `save-chan`
                    _               (while (a/poll! save-chan))
                    _               (mt/wait-for-result save-chan)
                    cached-result   (qp/process-query query)]
                (is (=? {:cache/details  {:cached     true
                                          :updated_at #t "2020-02-19T04:44:26.056Z[UTC]"
                                          :hash       some?}
                         :row_count 5
                         :status    :completed}
                        (dissoc cached-result :data))
                    "Results should be cached")
                (is (= (seq (-> original-result :cache/details :hash))
                       (seq (-> cached-result :cache/details :hash))))
                (is (= (dissoc original-result :cache/details)
                       (dissoc cached-result :cache/details))
                    "Cached result should be in the same format as the uncached result, except for added keys")))))))))

(deftest e2e-test-2
  (testing "Cached results don't impact average execution time"
    (let [save-execution-metadata-count       (atom 0)
          update-avg-execution-count          (atom 0)
          called-promise                      (promise)
          save-execution-metadata-original    (mt/original-fn #'process-userland-query/save-execution-metadata!*)
          save-query-update-avg-time-original (mt/original-fn #'query/save-queries-and-update-average-execution-times!)]
      ;; save-execution-metadata!* and save-queries-and-update-average-execution-times! are invoked from
      ;; the QP pipeline on worker threads that don't inherit *local-redefs* — use with-redefs.
      ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
      #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
      (with-redefs [process-userland-query/save-execution-metadata!*          (fn [query-executions]
                                                                                (swap! save-execution-metadata-count inc)
                                                                                (save-execution-metadata-original query-executions)
                                                                                (deliver called-promise true))
                    query/save-queries-and-update-average-execution-times! (fn [entries]
                                                                             (swap! update-avg-execution-count + (count entries))
                                                                             (save-query-update-avg-time-original entries))]
        (let [query  (assoc (mt/mbql-query venues {:order-by [[:asc $id]] :limit 42})
                            :cache-strategy (assoc (ttl-strategy) :multiplier 5000))
              q-hash (qp.util/query-hash query)]
          (with-mock-cache! [save-chan]
            (t2/delete! :model/Query :query_hash q-hash)
            (is (not (:cached (qp/process-query (qp/userland-query query)))))
            (a/alts!! [save-chan (a/timeout 200)]) ;; wait-for-result closes the channel
            (u/deref-with-timeout called-promise 500)
            (is (= 1 @save-execution-metadata-count))
            (is (= 1 @update-avg-execution-count))
            (let [avg-execution-time (query/average-execution-time-ms q-hash)]
              (is (pos? avg-execution-time))
              ;; rerun query getting cached results
              (is (=? {:cached ZonedDateTime}
                      (qp/process-query (qp/userland-query query))))
              (mt/wait-for-result save-chan)
              (is (= 2 @save-execution-metadata-count)
                  "Saving execution times of a cache lookup")
              (is (= 1 @update-avg-execution-count)
                  "Cached query execution should not update average query duration")
              (is (= avg-execution-time (query/average-execution-time-ms q-hash))))))))))

(def ^:private expected-inner-metadata
  (for [name ["ID"
              "NAME"
              "CATEGORY_ID"
              "LATITUDE"
              "LONGITUDE"
              "PRICE"]]
    {:name name}))

(deftest multiple-models-e2e-test
  (testing "caching works across the whole QP where two models have the same inner query"
    (let [inner-query (mt/mbql-query venues {:order-by [[:asc $id]], :limit 5})
          mp          (-> (mt/metadata-provider)
                          (qp.test-util/metadata-provider-with-cards-with-metadata-for-queries
                           [inner-query
                            inner-query])
                          (lib.tu/merged-mock-metadata-provider
                           {:cards [{:id   1
                                     :name "Model 1"
                                     :type :model}
                                    {:id   2
                                     :name "Model 2"
                                     :type :model}]}))
          model-1 (lib.metadata/card mp 1)
          model-2 (lib.metadata/card mp 2)]
      (testing "both models get :result_metadata containing model :idents"
        (doseq [the-model [model-1 model-2]]
          (is (=? expected-inner-metadata
                  (:result-metadata the-model)))))
      (qp.store/with-metadata-provider mp
        (with-mock-cache! [save-chan]
          (let [inner1 (-> (:dataset-query model-1)
                           (assoc :cache-strategy (ttl-strategy)))
                inner2 (-> (:dataset-query model-2)
                           (assoc :cache-strategy (ttl-strategy)))]
            (testing (format "\ninner1 = %s\ninner2 = %s" (pr-str inner1) (pr-str inner2))
              (is (true?
                   (boolean (#'cache/is-cacheable? inner1)))
                  "Query should be cacheable")
              (is (true?
                   (boolean (#'cache/is-cacheable? inner2)))
                  "Query should be cacheable")
              (mt/with-clock #t "2020-02-19T04:44:26.056Z[UTC]"
                (let [_            (qp/process-query inner1)
                      ;; clear any existing values in the `save-chan`
                      _            (while (a/poll! save-chan))
                      _            (mt/wait-for-result save-chan)
                      rerun-inner1 (qp/process-query inner1)
                      rerun-inner2 (qp/process-query inner2)]
                  (testing "\n\nInner queries are cached and have generic metadata"
                    (doseq [[the-model cached-results] [[model-1 rerun-inner1]
                                                        [model-2 rerun-inner2]]]
                      (testing (:name the-model)
                        (testing "results should be cached"
                          (is (=? {:cache/details {:cached     true
                                                   :updated_at #t "2020-02-19T04:44:26.056Z[UTC]"
                                                   :hash       some?}
                                   :row_count     5
                                   :status        :completed}
                                  (dissoc cached-results :data))))
                        (testing "should have correct **generic** metadata"
                          (is (=? expected-inner-metadata
                                  (-> cached-results :data :results_metadata :columns))))))))
                (let [outer1           (-> (mt/mbql-query nil {:source-table "card__1"})
                                           (assoc :cache-strategy (ttl-strategy)))
                      outer2           (-> (mt/mbql-query nil {:source-table "card__2"})
                                           (assoc :cache-strategy (ttl-strategy)))
                      original-result1 (qp/process-query outer1)
                      _                (while (a/poll! save-chan))
                      _                (mt/wait-for-result save-chan)
                      rerun-outer1     (qp/process-query outer1)
                      one-run-outer2   (qp/process-query outer2)]
                  (testing "Original results have correct model metadata"
                    (is (=? expected-inner-metadata
                            (-> original-result1 :data :results_metadata :columns))))
                  (testing "\n\nOuter queries are cached *separately*"
                    (is (=? {:cache/details {:cached     true
                                             :updated_at #t "2020-02-19T04:44:26.056Z[UTC]"
                                             :hash       some?}
                             :row_count     5
                             :status        :completed}
                            (dissoc rerun-outer1 :data))
                        "second run of model1 is cached")
                    (is (=? {:cache/details {:stored true
                                             :cached (symbol "nil #_\"key is not present.\"")
                                             :hash   some?}}
                            one-run-outer2)
                        "first run of model2 is stored, but not served from cache"))
                  (testing "\n\nOuter queries have model-specific metadata"
                    (doseq [[the-model cached-results] [[model-1 rerun-outer1]
                                                        [model-2 one-run-outer2]]]
                      (testing (:name the-model)
                        (is (=? expected-inner-metadata
                                (-> cached-results :data :results_metadata :columns)))))))))))))))

(deftest duplicate-native-queries-e2e-test
  (testing "caching works across the whole QP when two native cards have the same inner query"
    (let [inner-query (mt/native-query {:query "SELECT ID, NAME FROM venues ORDER BY ID LIMIT 5;"})
          mp          (-> (mt/metadata-provider)
                          (qp.test-util/metadata-provider-with-cards-with-metadata-for-queries
                           [inner-query
                            inner-query])
                          (lib.tu/merged-mock-metadata-provider
                           {:cards [{:id   1
                                     :name "Model 1"
                                     :type :model}
                                    {:id   2
                                     :name "Model 2"
                                     :type :model}]}))
          card-1 (lib.metadata/card mp 1)
          card-2 (lib.metadata/card mp 2)]
      (qp.store/with-metadata-provider mp
        (testing "both cards get :result_metadata containing the card's :entity_id"
          (is (=? [{:name "ID"}
                   {:name "NAME"}]
                  (:result-metadata card-1)))
          (is (=? [{:name "ID"}
                   {:name "NAME"}]
                  (:result-metadata card-2))))
        (with-mock-cache! [save-chan]
          (let [query1 (-> (:dataset-query card-1)
                           (assoc :cache-strategy (ttl-strategy)))
                query2 (-> (:dataset-query card-2)
                           (assoc :cache-strategy (ttl-strategy)))]
            (testing (format "\nquery1 = %s\nquery2 = %s" (pr-str query1) (pr-str query2))
              (is (true?
                   (boolean (#'cache/is-cacheable? query1)))
                  "Query should be cacheable")
              (is (true?
                   (boolean (#'cache/is-cacheable? query2)))
                  "Query should be cacheable")
              (mt/with-clock #t "2020-02-19T04:44:26.056Z[UTC]"
                (let [_                (qp/process-query query1)
                      ;; clear any existing values in the `save-chan`
                      _                (while (a/poll! save-chan))
                      _                (mt/wait-for-result save-chan)
                      rerun-query1     (qp/process-query query1)
                      rerun-query2     (qp/process-query query2)]
                  (testing "\n\nNative queries are cached and return card-specific metadata"
                    (is (= (-> rerun-query1 :cache/details :hash codecs/bytes->hex)
                           (-> rerun-query2 :cache/details :hash codecs/bytes->hex))
                        "these two queries must have the same hash, or this whole test is not testing anything")
                    (doseq [[the-card cached-results] [[card-1 rerun-query1]
                                                       [card-2 rerun-query2]]]
                      (testing (:name the-card)
                        (testing "results should be cached"
                          (is (=? {:cache/details  {:cached     true
                                                    :updated_at #t "2020-02-19T04:44:26.056Z[UTC]"
                                                    :hash       some?}
                                   :row_count 5
                                   :status    :completed}
                                  (dissoc cached-results :data))))
                        (testing "should have correct **card-specific** metadata"
                          (is (=? [{:name "ID"}
                                   {:name "NAME"}]
                                  (-> cached-results :data :results_metadata :columns))))))))))))))))

(deftest insights-from-cache-test
  (testing "Insights should work on cached results (#12556)"
    (with-mock-cache! [save-chan]
      (let [query (-> checkins
                      (mt/mbql-query {:breakout    [!month.date]
                                      :aggregation [[:count]]})
                      (assoc :cache-strategy (ttl-strategy)))]
        (qp/process-query query)
        ;; clear any existing values in the `save-chan`
        (while (a/poll! save-chan))
        (mt/wait-for-result save-chan)
        (is (= {:previous-value 24
                :unit           :month
                :offset         -45.27
                :last-change    -0.46
                :last-value     13
                :col            "count"}
               (tu/round-all-decimals 2 (-> query
                                            qp/process-query
                                            :data
                                            :insights
                                            first
                                            (dissoc :best-fit :slope)))))))))

(deftest export-test
  (testing "Should be able to cache results streaming as an alternate download format, e.g. csv"
    (with-mock-cache! [save-chan]
      (let [query (assoc (mt/mbql-query venues {:order-by [[:asc $id]], :limit 6})
                         :cache-strategy (ttl-strategy))]
        (with-open [os (java.io.ByteArrayOutputStream.)]
          (qp.streaming/do-with-streaming-rff
           :csv os
           (fn [rff]
             (qp/process-query query rff)))
          (mt/wait-for-result save-chan))
        (is (true?
             (:cached (:cache/details (qp/process-query query))))
            "Results should be cached")
        (let [uncached-results (with-open [ostream (java.io.PipedOutputStream.)
                                           istream (java.io.PipedInputStream. ostream)
                                           reader  (java.io.InputStreamReader. istream)]
                                 (qp.streaming/do-with-streaming-rff
                                  :csv ostream
                                  (fn [rff]
                                    (qp/process-query (dissoc query :cache-strategy) rff)))
                                 (vec (csv/read-csv reader)))]
          (mt/with-dynamic-fn-redefs [sql-jdbc.execute/execute-reducible-query (fn [& _]
                                                                                 (throw (Exception. "Should be cached!")))]
            (with-open [ostream (java.io.PipedOutputStream.)
                        istream (java.io.PipedInputStream. ostream)
                        reader  (java.io.InputStreamReader. istream)]
              (qp.streaming/do-with-streaming-rff
               :csv ostream
               (fn [rff]
                 (qp/process-query query rff)))
              (is (= uncached-results
                     (vec (csv/read-csv reader)))
                  "CSV results should match results when caching isn't in play"))))))))

(deftest caching-across-different-formats-test
  (testing "If we run a query with a download format such as CSV we should be able to use cached results elsewhere"
    (let [query          (mt/mbql-query venues {:order-by [[:asc $id]], :limit 7})
          normal-results (qp/process-query query)]
      (is (= false
             (boolean (:cached normal-results)))
          "Query shouldn't be cached when running without mock cache in place")
      (with-mock-cache! [save-chan]
        (let [query (assoc query :cache-strategy (ttl-strategy))]
          (with-open [os (java.io.ByteArrayOutputStream.)]
            (qp.streaming/do-with-streaming-rff
             :csv os
             (fn [rff]
               (is (= false
                      (boolean (:cached (qp/process-query query rff))))
                   "Query shouldn't be cached after first run with the mock cache in place")))
            (mt/wait-for-result save-chan))
          (is (= (-> (assoc normal-results :cache/details {:cached true})
                     (m/dissoc-in [:data :results_metadata :checksum]))
                 (-> (qp/process-query query)
                     (update :cache/details select-keys [:cached])
                     (m/dissoc-in [:data :results_metadata :checksum])))
              "Query should be cached and results should match those ran without cache"))))))

(def stub-no-op-cache-backend
  (reify i/CacheBackend
    (cached-results [_ _ respond] (respond nil nil))
    (save-results! [_ _ _])
    (purge-old-entries! [_ _])
    (delete-entry! [_ _])
    (try-acquire-refresh-lease! [_ _ _] true)))

(deftest ^:parallel caching-big-resultsets
  (binding [cache/*backend* stub-no-op-cache-backend]
    (testing "Make sure we can save large result sets without tripping over internal async buffers"
      (is (= 10000 (count (transduce identity
                                     (#'cache/save-results-xform 0 {} (byte 0) (ttl-strategy) conj)
                                     (repeat 10000 [1]))))))
    (testing "Make sure we don't block somewhere if we decide not to save results"
      (is (= 10000 (count (transduce identity
                                     (#'cache/save-results-xform (u/start-timer) {} (byte 0) (ttl-strategy) conj)
                                     (repeat 10000 [1]))))))
    (testing "Make sure we properly handle situations where we abort serialization (e.g. due to result being too big)"
      (let [max-bytes (* (metabase.cache.core/query-caching-max-kb) 1024)]
        (is (= max-bytes (count (transduce identity
                                           (#'cache/save-results-xform 0 {} (byte 0) (ttl-strategy) conj)
                                           (repeat max-bytes [1])))))))))

(deftest perms-checks-should-still-apply-test
  (testing "Double-check that perms checks still happen even for cached results"
    (mt/with-temp-copy-of-db
      (mt/with-no-data-perms-for-all-users!
        (mt/with-test-user :rasta
          (with-mock-cache! [save-chan]
            (letfn [(run-forbidden-query []
                      (qp/process-query (assoc (mt/mbql-query checkins {:aggregation [[:count]]})
                                               :cache-strategy (ttl-strategy))))]
              (testing "Shouldn't be allowed to run a query if we don't have perms for it"
                (is (thrown-with-msg?
                     clojure.lang.ExceptionInfo
                     #"You do not have permissions to run this query"
                     (run-forbidden-query))))
              (testing "Run forbidden query as superuser to populate the cache"
                (request/with-current-user (mt/user->id :crowberto)
                  (is (= [[1000]]
                         (mt/rows (run-forbidden-query))))))
              (testing "Cache entry should be saved within 5 seconds"
                (let [[_ chan] (a/alts!! [save-chan (a/timeout 5000)])]
                  (is (= save-chan
                         chan))))
              (testing "Run forbidden query again as superuser again, should be cached"
                (request/with-current-user (mt/user->id :crowberto)
                  (is (=? {:cache/details {:cached     true
                                           :updated_at some?
                                           :hash some?}}
                          (run-forbidden-query)))))
              (testing "Run query as regular user, should get perms Exception even though result is cached"
                (is (thrown-with-msg?
                     clojure.lang.ExceptionInfo
                     #"You do not have permissions to run this query"
                     (run-forbidden-query)))))))))))

(deftest cached-results-native-form-requires-native-query-perms-test
  (testing "Cached results don't return the compiled query to a user without native query perms"
    (mt/with-temp-copy-of-db
      (mt/with-no-data-perms-for-all-users!
        (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
        (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :query-builder)
        (with-mock-cache! [save-chan]
          (letfn [(run-query []
                    (qp/process-query (assoc (mt/mbql-query checkins {:aggregation [[:count]]})
                                             :cache-strategy (ttl-strategy))))]
            (testing "Run query as superuser to populate the cache"
              (request/with-current-user (mt/user->id :crowberto)
                (is (=? {:data {:native_form some?}}
                        (run-query)))))
            (mt/wait-for-result save-chan)
            (testing "Cached results for the superuser still include the compiled query"
              (request/with-current-user (mt/user->id :crowberto)
                (is (=? {:cache/details {:cached true}
                         :data          {:native_form some?}}
                        (run-query)))))
            (testing "Cached results for a user without native query perms don't include the compiled query"
              (mt/with-test-user :rasta
                (let [result (run-query)]
                  (is (=? {:cache/details {:cached true}
                           :data          {:rows [[1000]]}}
                          result))
                  (is (nil? (get-in result [:data :native_form]))))))))))))

(deftest cached-results-strip-remap-dictionaries-test
  (testing "Cached results don't carry the remap dictionaries, even from an entry cached before they were stripped"
    (let [mp    (-> (mt/metadata-provider)
                    (lib.tu/remap-metadata-provider (mt/id :venues :category_id) {4 "Foo", 11 "Bar"})
                    (lib.tu/remap-metadata-provider (mt/id :venues :price) (mt/id :categories :name)))
          field #(lib.metadata/field mp (mt/id :venues %))
          query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                    (lib/with-fields [(field :id) (field :category_id) (field :price)])
                    (lib/order-by (field :id))
                    (lib/limit 2)
                    (assoc :cache-strategy (ttl-strategy)))]
      (with-mock-cache! [save-chan]
        (letfn [(remap-keys [result]
                  (->> (tree-seq coll? seq result)
                       (filter map?)
                       (mapcat keys)
                       (filter #{:lib/internal-remap :lib/external-remap})))]
          (testing "Populate the cache with results that still carry the dictionaries"
            (mt/with-dynamic-fn-redefs [qp.add-remaps/strip-remap-dictionaries (fn [_query rff] rff)]
              (is (= #{:lib/internal-remap :lib/external-remap}
                     (set (remap-keys (qp/process-query query))))))
            (mt/wait-for-result save-chan))
          (let [result (qp/process-query query)]
            (is (=? {:cache/details {:cached true}
                     :data          {:rows [[1 4 3 "Foo"]
                                            [2 11 2 "Bar"]]}}
                    result))
            (is (empty? (remap-keys result)))))))))

(deftest ^:parallel cached-results-rff-preserves-fresh-accumulator-test
  (testing "On cache hit, the rff chain's accumulator (with any modifications from middlewares
            like update-viz-settings) must not be clobbered by the replayed cached final-metadata
            map. Before the fix, `([acc row] (vreset! final-metadata row))` returned the row,
            replacing `acc`. Regression for #72922."
    (let [cached-results-rff @#'cache/cached-results-rff
          ;; An rff that injects a sentinel `:fresh` into metadata, the same shape
          ;; `update-viz-settings` uses to inject fresh viz-settings on cache hit.
          fresh-injecting-rff (fn [metadata]
                                (qp.reducible/default-rff (assoc metadata :viz-settings {:fresh "fresh-value"})))
          rf ((cached-results-rff fresh-injecting-rff (byte-array 1))
              {:last-ran (t/zoned-date-time) :cache-version 1 :cols [{:name "x"}]})
          ;; Simulate a cached replay: two actual row vectors, then the final cached
          ;; result map (which used to stomp acc).
          acc (reduce rf (rf)
                      [[1] [2]
                       {:data {:cols [{:name "x"}] :results_timezone "stale-value"}}])
          result (rf acc)]
      (is (= "fresh-value" (get-in result [:data :viz-settings :fresh]))
          "Fresh value injected by the rff chain must survive the cached-final-metadata replay")
      (is (= "stale-value" (get-in result [:data :results_timezone]))
          "Stale-only keys from @final-metadata are still deep-merged in")
      (is (= [[1] [2]] (get-in result [:data :rows]))
          "Replayed cached rows are preserved"))))

(deftest cache-key-without-copy-records-is-the-query-hash-test
  (testing "with no copy record in its Database, cached results keep the key they had before copy records existed"
    (let [query {:database (mt/id), :type :native, :native {:query "SELECT 1"}}]
      (testing "premise: the Database has no copy record"
        (is (zero? (t2/count :model/TableWorkspaceCopy :database_id (mt/id)))))
      (doseq [[what worktree-ids] {"in a process that knows of no copy record"
                                   []

                                   "in a process that knows the default worktree has records"
                                   [mdb/default-worktree-id]}]
        (testing what
          (with-copy-worktrees worktree-ids
            (is (= (vec (qp.util/query-hash query))
                   (vec (#'cache/cache-key query))))))))))
