(ns metabase.tracing.core-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.config.core :as config]
   [metabase.test :as mt]
   [metabase.tracing.core :as tracing]
   [metabase.tracing.settings :as tracing.settings]
   [metabase.tracing.test-util :as tracing.tu]
   [steffan-westcott.clj-otel.api.otel :as otel]
   [steffan-westcott.clj-otel.api.trace.span :as span]
   [steffan-westcott.clj-otel.sdk.otel-sdk :as otel-sdk])
  (:import
   (io.opentelemetry.api.trace Span SpanContext TraceFlags TraceState)
   (io.opentelemetry.sdk OpenTelemetrySdk)
   (io.opentelemetry.sdk.testing.exporter InMemorySpanExporter)
   (io.opentelemetry.sdk.trace SdkTracerProvider)
   (io.opentelemetry.sdk.trace.export SimpleSpanProcessor)
   (org.apache.logging.log4j ThreadContext)))

(set! *warn-on-reflection* true)

(deftest current-trace-id-test
  (testing "no span is open: nil"
    (is (nil? (tracing/current-trace-id))))
  (testing "a span is open: the id of its trace"
    (let [trace-id "0af7651916cd43dd8448eb211c80319c"
          span     (Span/wrap (SpanContext/create trace-id "b7ad6b7169203331"
                                                  (TraceFlags/getSampled) (TraceState/getDefault)))]
      (with-open [_scope (.makeCurrent span)]
        (is (= trace-id (tracing/current-trace-id))))
      (is (nil? (tracing/current-trace-id))))))

(deftest group-enabled?-disabled-by-default-test
  (testing "group-enabled? returns false when tracing is not initialized"
    ;; By default, enabled-groups atom is nil (tracing not initialized)
    (is (not (tracing/group-enabled? :qp)))
    (is (not (tracing/group-enabled? :sync)))
    (is (not (tracing/group-enabled? :api)))))

(deftest init-enabled-groups!-all-test
  (testing "init-enabled-groups! with 'all' enables all groups"
    (try
      (tracing/init-enabled-groups! "all" "INFO")
      (is (tracing/group-enabled? :qp))
      (is (tracing/group-enabled? :sync))
      (is (tracing/group-enabled? :api))
      (is (tracing/group-enabled? :db-user))
      (is (tracing/group-enabled? :db-app))
      (is (tracing/group-enabled? :tasks))
      (is (tracing/group-enabled? :events))
      ;; even non-registered groups should be enabled with :all
      (is (tracing/group-enabled? :nonexistent-group))
      (finally
        (tracing/shutdown-groups!)))))

(deftest init-enabled-groups!-selective-test
  (testing "init-enabled-groups! with comma-separated list enables only those groups"
    (try
      (tracing/init-enabled-groups! "qp,api,db-user" "INFO")
      (is (tracing/group-enabled? :qp))
      (is (tracing/group-enabled? :api))
      (is (tracing/group-enabled? :db-user))
      (is (not (tracing/group-enabled? :sync)))
      (is (not (tracing/group-enabled? :tasks)))
      (is (not (tracing/group-enabled? :events)))
      (is (not (tracing/group-enabled? :db-app)))
      (finally
        (tracing/shutdown-groups!)))))

(deftest init-enabled-groups!-whitespace-test
  (testing "init-enabled-groups! handles whitespace in group names"
    (try
      (tracing/init-enabled-groups! " qp , sync " "INFO")
      (is (tracing/group-enabled? :qp))
      (is (tracing/group-enabled? :sync))
      (is (not (tracing/group-enabled? :api)))
      (finally
        (tracing/shutdown-groups!)))))

(deftest shutdown-groups!-test
  (testing "shutdown-groups! disables all groups"
    (tracing/init-enabled-groups! "all" "INFO")
    (is (tracing/group-enabled? :qp))
    (tracing/shutdown-groups!)
    (is (not (tracing/group-enabled? :qp)))))

(deftest register-group!-test
  (testing "register-group! adds groups to the registry"
    (tracing/register-group! :test-group "A test group")
    (is (contains? (tracing/registered-groups) :test-group))
    (is (= "A test group" (:description (:test-group (tracing/registered-groups)))))))

(deftest built-in-groups-registered-test
  (testing "all built-in groups are registered"
    (let [groups (tracing/registered-groups)]
      (is (contains? groups :qp))
      (is (contains? groups :sync))
      (is (contains? groups :tasks))
      (is (contains? groups :api))
      (is (contains? groups :db-user))
      (is (contains? groups :db-app))
      (is (contains? groups :events)))))

(deftest with-span-disabled-executes-body-test
  (testing "with-span executes body when tracing is disabled (no-op wrapper)"
    ;; Tracing not initialized, so group-enabled? returns false
    (tracing/shutdown-groups!)
    (is (= 42 (tracing/with-span :qp "test-span" {} 42)))
    (is (= "hello" (tracing/with-span :qp "test-span" {} "hello")))
    (let [side-effect (atom false)]
      (tracing/with-span :qp "test-span" {}
        (reset! side-effect true))
      (is @side-effect))))

(deftest add-span-attrs!-disabled-is-noop-test
  (testing "add-span-attrs! returns nil when the trace group is disabled"
    ;; Tracing not initialized, so group-enabled? returns false
    (tracing/shutdown-groups!)
    (is (nil? (tracing/add-span-attrs! :tasks {:transform/incremental true})))))

(deftest add-span-attrs!-detects-duplicate-keys-test
  (testing "duplicate against with-span attrs throws (same value)"
    (tracing.tu/with-span-exporter [_exporter]
      (try
        (tracing/init-enabled-groups! "tasks" "INFO")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"Span attribute already set"
                              (tracing/with-span :tasks "test.span" {:foo/k 1}
                                (tracing/add-span-attrs! :tasks {:foo/k 1}))))
        (finally
          (tracing/shutdown-groups!)))))
  (testing "duplicate against with-span attrs throws (different value)"
    (tracing.tu/with-span-exporter [_exporter]
      (try
        (tracing/init-enabled-groups! "tasks" "INFO")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"Span attribute already set"
                              (tracing/with-span :tasks "test.span" {:foo/k 1}
                                (tracing/add-span-attrs! :tasks {:foo/k 2}))))
        (finally
          (tracing/shutdown-groups!)))))
  (testing "duplicate across two add-span-attrs! calls throws"
    (tracing.tu/with-span-exporter [_exporter]
      (try
        (tracing/init-enabled-groups! "tasks" "INFO")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"Span attribute already set"
                              (tracing/with-span :tasks "test.span" {}
                                (tracing/add-span-attrs! :tasks {:foo/k "first"})
                                (tracing/add-span-attrs! :tasks {:foo/k "second"}))))
        (finally
          (tracing/shutdown-groups!)))))
  (testing "distinct keys across with-span and add-span-attrs! are allowed"
    (tracing.tu/with-span-exporter [exporter]
      (try
        (tracing/init-enabled-groups! "tasks" "INFO")
        (tracing/with-span :tasks "test.span" {:foo/a 1}
          (tracing/add-span-attrs! :tasks {:foo/b 2}))
        (let [attrs (-> exporter tracing.tu/finished-spans first :attrs)]
          (is (= 1 (get attrs "foo.a")))
          (is (= 2 (get attrs "foo.b"))))
        (finally
          (tracing/shutdown-groups!))))))

(deftest add-span-attrs!-prod-mode-drops-duplicates-test
  (testing "in non-dev/test mode, duplicate keys are dropped (with warn log) and the rest is written"
    (tracing.tu/with-span-exporter [exporter]
      (try
        (tracing/init-enabled-groups! "tasks" "INFO")
        (with-redefs [config/is-dev?  false
                      config/is-test? false]
          (tracing/with-span :tasks "test.span" {:foo/seed 1}
            (tracing/add-span-attrs! :tasks {:foo/seed 999 :foo/added 2})))
        (let [attrs (-> exporter tracing.tu/finished-spans first :attrs)]
          (is (= 1 (get attrs "foo.seed"))  "duplicate seed kept its original value (the second write was dropped)")
          (is (= 2 (get attrs "foo.added")) "non-duplicate added was written"))
        (finally
          (tracing/shutdown-groups!))))))

(deftest add-span-attrs!-merges-onto-finished-span-test
  (testing "attrs from with-span and add-span-attrs! both land on the same finished span; empty/nil attrs do not contribute"
    (tracing.tu/with-span-exporter [exporter]
      (try
        (tracing/init-enabled-groups! "tasks" "INFO")
        (tracing/with-span :tasks "test.span" {:foo/id 42 :foo/seed "yes"}
          (tracing/add-span-attrs! :tasks {:foo/incremental true})
          (tracing/add-span-attrs! :tasks {:foo/full-incremental-run false})
          (tracing/add-span-attrs! :tasks {})
          (tracing/add-span-attrs! :tasks nil))
        ;; clj-otel encodes namespaced keywords with `.` separator and `-` as `_`,
        ;; e.g. :foo/full-incremental-run -> "foo.full_incremental_run".
        ;; It also auto-adds default attrs (thread.*, code.*) on every span, so we filter to our prefix
        ;; before counting to detect any spurious contributions.
        (let [finished  (tracing.tu/finished-spans exporter)
              span      (first finished)
              our-attrs (into {} (filter (fn [[^String k _]] (.startsWith k "foo."))) (:attrs span))]
          (is (= 1 (count finished)))
          (is (= "test.span" (:name span)))
          (is (= 4 (count our-attrs)) "exactly the four contributed attrs, nothing extra under our prefix")
          (is (= 42 (get our-attrs "foo.id")))
          (is (= "yes" (get our-attrs "foo.seed")))
          (is (true? (get our-attrs "foo.incremental")))
          (is (false? (get our-attrs "foo.full_incremental_run"))))
        (finally
          (tracing/shutdown-groups!))))))

(deftest inject-trace-level-into-mdc-test
  (testing "inject-trace-id-into-mdc! sets trace_level in MDC from cached setting"
    (try
      (tracing/init-enabled-groups! "all" "DEBUG")
      (tracing/inject-trace-id-into-mdc!)
      (is (= "DEBUG" (ThreadContext/get "trace_level")))
      (tracing/clear-trace-id-from-mdc!)
      (is (nil? (ThreadContext/get "trace_level")))
      (finally
        (tracing/shutdown-groups!))))
  (testing "inject-trace-id-into-mdc! does not set trace_level when tracing is not initialized"
    (tracing/shutdown-groups!)
    (tracing/inject-trace-id-into-mdc!)
    (is (nil? (ThreadContext/get "trace_level")))
    (tracing/clear-trace-id-from-mdc!)))

(deftest trace-log-level-values-test
  (testing "each valid log level is correctly cached and injected into MDC"
    (doseq [level ["INFO" "DEBUG" "TRACE"]]
      (testing (str "level=" level)
        (try
          (tracing/init-enabled-groups! "all" level)
          (tracing/inject-trace-id-into-mdc!)
          (is (= level (ThreadContext/get "trace_level")))
          (finally
            (tracing/clear-trace-id-from-mdc!)
            (tracing/shutdown-groups!)))))))

(deftest trace-log-level-nil-defaults-to-info-test
  (testing "nil log-level-str defaults to INFO"
    (try
      (tracing/init-enabled-groups! "all" nil)
      (tracing/inject-trace-id-into-mdc!)
      (is (= "INFO" (ThreadContext/get "trace_level")))
      (finally
        (tracing/clear-trace-id-from-mdc!)
        (tracing/shutdown-groups!)))))

(deftest shutdown-clears-trace-log-level-test
  (testing "shutdown-groups! clears trace_level so MDC injection becomes a no-op"
    (tracing/init-enabled-groups! "all" "DEBUG")
    (tracing/shutdown-groups!)
    (tracing/inject-trace-id-into-mdc!)
    (is (nil? (ThreadContext/get "trace_level")))
    (tracing/clear-trace-id-from-mdc!)))

(deftest reinit-changes-trace-log-level-test
  (testing "re-initializing with a different log level updates the cached value"
    (try
      (tracing/init-enabled-groups! "all" "DEBUG")
      (tracing/inject-trace-id-into-mdc!)
      (is (= "DEBUG" (ThreadContext/get "trace_level")))
      (tracing/clear-trace-id-from-mdc!)
      ;; re-init with different level
      (tracing/init-enabled-groups! "all" "TRACE")
      (tracing/inject-trace-id-into-mdc!)
      (is (= "TRACE" (ThreadContext/get "trace_level")))
      (finally
        (tracing/clear-trace-id-from-mdc!)
        (tracing/shutdown-groups!)))))

;;; ------------------------------------------ Forced Trace ID Tests -------------------------------------------

(deftest force-trace-id-basic-test
  (testing "force-trace-id! sets value, get-and-clear-forced-trace-id! returns and clears it"
    (tracing/force-trace-id! "abcdef1234567890abcdef1234567890")
    (is (= "abcdef1234567890abcdef1234567890" (tracing/get-and-clear-forced-trace-id!)))
    ;; second call returns nil (already consumed)
    (is (nil? (tracing/get-and-clear-forced-trace-id!)))))

(deftest force-trace-id-nil-when-not-set-test
  (testing "get-and-clear-forced-trace-id! returns nil when nothing is forced"
    (tracing/clear-forced-trace-id!)
    (is (nil? (tracing/get-and-clear-forced-trace-id!)))))

(deftest clear-forced-trace-id-test
  (testing "clear-forced-trace-id! removes the value without consuming it"
    (tracing/force-trace-id! "1111111111111111aaaaaaaaaaaaaaaa")
    (tracing/clear-forced-trace-id!)
    (is (nil? (tracing/get-and-clear-forced-trace-id!)))))

(deftest force-trace-id-thread-isolation-test
  (testing "forced trace ID is thread-local — other threads don't see it"
    (tracing/force-trace-id! "aaaa0000bbbb1111cccc2222dddd3333")
    (let [other-thread-result (promise)]
      (.start (Thread. (fn []
                         (deliver other-thread-result (tracing/get-and-clear-forced-trace-id!)))))
      (is (nil? (deref other-thread-result 1000 :timeout)))
      ;; still available on this thread
      (is (= "aaaa0000bbbb1111cccc2222dddd3333" (tracing/get-and-clear-forced-trace-id!))))))

(deftest nested-with-span-restores-mdc-test
  (testing "nested with-span restores parent MDC values instead of clearing them"
    (try
      (tracing/init-enabled-groups! "all" "DEBUG")
      ;; Simulate what wrap-trace does: inject MDC for the root span
      (tracing/inject-trace-id-into-mdc!)
      (let [root-trace-id (ThreadContext/get "trace_id")
            root-span-id  (ThreadContext/get "span_id")]
        (is (some? root-trace-id) "root trace_id should be set")
        (is (some? root-span-id) "root span_id should be set")
        ;; Run a child with-span (simulates db-app.read-check, etc.)
        (tracing/with-span :db-app "db-app.test-child" {}
          ;; Inside child span, MDC should have values
          (is (some? (ThreadContext/get "trace_id")) "child trace_id should be set")
          (is (some? (ThreadContext/get "span_id")) "child span_id should be set"))
        ;; After child exits, parent MDC should be RESTORED, not cleared
        (is (= root-trace-id (ThreadContext/get "trace_id"))
            "trace_id should be restored to parent value after child span exits")
        (is (= root-span-id (ThreadContext/get "span_id"))
            "span_id should be restored to parent value after child span exits")
        (is (= "DEBUG" (ThreadContext/get "trace_level"))
            "trace_level should still be set after child span exits"))
      (finally
        (tracing/clear-trace-id-from-mdc!)
        (tracing/shutdown-groups!))))
  (testing "outermost with-span still clears MDC when no parent values exist"
    (try
      (tracing/init-enabled-groups! "all" "INFO")
      ;; No prior MDC set — this with-span is the outermost
      (ThreadContext/remove "trace_id")
      (ThreadContext/remove "span_id")
      (tracing/with-span :qp "qp.test" {}
        (is (some? (ThreadContext/get "trace_id"))))
      ;; After outermost exits, MDC should be cleared
      (is (nil? (ThreadContext/get "trace_id")) "trace_id should be cleared after outermost span")
      (is (nil? (ThreadContext/get "span_id")) "span_id should be cleared after outermost span")
      (finally
        (tracing/clear-trace-id-from-mdc!)
        (tracing/shutdown-groups!)))))

(deftest with-span-pyroscope-root-span-noop-test
  (testing "with-span calls pyroscope set/clear for root spans (no-op without agent)"
    (try
      (tracing/init-enabled-groups! "all" "INFO")
      (ThreadContext/remove "trace_id")
      (ThreadContext/remove "span_id")
      ;; Root span — no prior MDC context. Pyroscope calls are no-ops but must not throw.
      (is (= :ok (tracing/with-span :tasks "task.test-job" {} :ok)))
      (finally
        (tracing/clear-trace-id-from-mdc!)
        (tracing/shutdown-groups!))))
  (testing "with-span skips pyroscope for nested spans (parent MDC already set)"
    (try
      (tracing/init-enabled-groups! "all" "INFO")
      (ThreadContext/remove "trace_id")
      (ThreadContext/remove "span_id")
      ;; Outer with-span sets MDC → inner with-span sees prev-span-id → skips pyroscope
      (tracing/with-span :tasks "task.outer" {}
        (is (some? (ThreadContext/get "span_id")) "outer span should have MDC")
        (is (= :inner-ok (tracing/with-span :qp "qp.inner" {} :inner-ok))))
      (finally
        (tracing/clear-trace-id-from-mdc!)
        (tracing/shutdown-groups!))))
  (testing "rapid root span cycles don't throw or leak pyroscope state"
    (try
      (tracing/init-enabled-groups! "all" "INFO")
      (dotimes [_ 50]
        (ThreadContext/remove "trace_id")
        (ThreadContext/remove "span_id")
        (tracing/with-span :tasks "task.rapid" {} :ok))
      (finally
        (tracing/clear-trace-id-from-mdc!)
        (tracing/shutdown-groups!)))))

(deftest failed-init-closes-the-sdk-test
  (testing "an init that fails after building the SDK closes it and leaves no default behind"
    (let [closed   (atom [])
          defaults (atom [])
          tracers  (atom [])]
      (mt/with-dynamic-fn-redefs [tracing.settings/tracing-enabled (constantly true)
                                  tracing/build-otel-sdk          (constantly ::sdk)
                                  tracing/init-enabled-groups!    (fn [& _] (throw (ex-info "bad groups" {})))
                                  otel/set-default-otel!          #(swap! defaults conj %)
                                  span/get-tracer                 (constantly ::tracer)
                                  span/set-default-tracer!        #(swap! tracers conj %)
                                  otel-sdk/close-otel-sdk!        #(swap! closed conj %)]
        (tracing/init!))
      (is (= {:closed [::sdk], :defaults [::sdk nil], :tracers [::tracer nil]}
             {:closed @closed, :defaults @defaults, :tracers @tracers})))))

(defn- in-memory-sdk ^OpenTelemetrySdk [exporter]
  (-> (OpenTelemetrySdk/builder)
      (.setTracerProvider (-> (SdkTracerProvider/builder)
                              (.addSpanProcessor (SimpleSpanProcessor/create exporter))
                              (.build)))
      (.build)))

(deftest spans-reach-the-running-sdk-test
  (testing "a span that starts as soon as tracing starts, on the first start or after a restart, reaches the running SDK"
    (let [[first-exporter second-exporter :as exporters] [(InMemorySpanExporter/create) (InMemorySpanExporter/create)]
          sdks          (atom (mapv in-memory-sdk exporters))
          enable-groups (mt/original-fn #'tracing/init-enabled-groups!)
          ;; read before a stop, which shuts the exporter down and so clears its spans
          span-names    #(mapv :name (tracing.tu/finished-spans %))]
      (mt/with-dynamic-fn-redefs [tracing.settings/tracing-enabled (constantly true)
                                  tracing/build-otel-sdk          (fn [_]
                                                                    (let [[sdk & more] @sdks]
                                                                      (reset! sdks more)
                                                                      sdk))
                                  tracing/init-enabled-groups!    (fn [groups-str log-level-str]
                                                                    (enable-groups groups-str log-level-str)
                                                                    (tracing/with-span :tasks "task.during-start" {} nil))]
        (try
          (tracing/init!)
          (let [first-start (span-names first-exporter)]
            (tracing/shutdown!)
            (tracing/init!)
            (is (= {:first-start ["task.during-start"], :restart ["task.during-start"]}
                   {:first-start first-start, :restart (span-names second-exporter)})))
          (finally
            (tracing/shutdown!)))))))
