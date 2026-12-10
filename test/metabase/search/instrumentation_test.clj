(ns metabase.search.instrumentation-test
  (:require
   [clojure.test :refer [deftest is]]
   [metabase.analytics-interface.core :as analytics]
   [metabase.search.instrumentation :as instrumentation]
   [metabase.test :as mt]
   [metabase.tracing.core :as tracing]
   [metabase.tracing.test-util :as tracing.tu]))

(set! *warn-on-reflection* true)

(defn- search-context [engine]
  {:search-engine                  engine
   :models                         #{"card"}
   :archived?                      false
   :current-user-id                1
   :is-superuser?                  true
   :is-data-analyst?                false
   :is-impersonated-user?           false
   :is-sandboxed-user?              false
   :is-routed-user?                 false
   :model-ancestors?                false
   :enabled-transform-source-types #{}})

(deftest search-operation-histogram-test
  (mt/with-prometheus-system! [_ system]
    (let [metric   :metabase-search/operation-duration-ms
          partial  (with-meta [] {:failed-queries ["orders"]})
          rejected (ex-info "Invalid date filter" {:status-code 400})
          failure  (ex-info "Permit timeout" {:status-code 503})]
      (is (= {:data []} (instrumentation/with-operation :api (constantly {:data []}))))
      (is (identical? partial (instrumentation/with-operation :metabot (constantly partial))))
      (is (identical? rejected (try (instrumentation/with-operation :api #(throw rejected))
                                    (catch Exception e e))))
      (is (identical? failure (try (instrumentation/with-operation :metabot #(throw failure))
                                   (catch Exception e e))))
      (doseq [labels [{:caller "api", :outcome "success"}
                      {:caller "api", :outcome "rejected"}
                      {:caller "metabot", :outcome "partial"}
                      {:caller "metabot", :outcome "error"}]]
        (is (= 1.0 (:count (mt/metric-value system metric labels))))))))

(deftest rank-histogram-test
  (mt/with-prometheus-system! [port system]
    (let [ctx      (assoc (search-context :search.engine/appdb) :telemetry-caller :api :search-string "orders")
          rejected (ex-info "Invalid filter" {:status-code 400})]
      (is (= [] (instrumentation/with-stage ctx :rank (constantly []))))
      (is (identical? rejected (try (instrumentation/with-stage ctx :rank #(throw rejected))
                                    (catch Exception e e))))
      (is (thrown? ArithmeticException (instrumentation/with-stage ctx :rank #(/ 1 0))))
      (doseq [outcome ["success" "rejected" "error"]]
        (is (= 1.0 (:count (mt/metric-value system :metabase-search/rank-duration-ms
                                            {:caller "api", :engine "appdb", :outcome outcome})))))
      (is (re-find #"metabase_search_rank_duration_ms_count\{[^}]*engine=\"appdb\""
                   (slurp (str "http://localhost:" port "/metrics")))))))

(deftest stage-counter-test
  (let [counted (atom [])
        ctx     (fn [caller] (assoc (search-context :search.engine/appdb) :telemetry-caller caller))]
    (mt/with-dynamic-fn-redefs [analytics/inc! (fn [& args] (swap! counted conj (vec args)))]
      (instrumentation/with-stage (ctx :mcp) :page (constantly {:data []}))
      (is (thrown? ArithmeticException (instrumentation/with-stage (ctx :metabot) :enrich #(/ 1 0))))
      (instrumentation/with-stage (ctx :metabot) :queue (constantly nil))
      ;; Not counted: stages that overlap the summed ones, and a search with no instrumented caller.
      (instrumentation/with-stage (ctx :api) :request (constantly {:data []}))
      (instrumentation/with-stage (ctx nil) :rank (constantly [])))
    (is (=? [[:metabase-search/stage-ms {:caller "mcp", :stage "page"} #(<= 0 %)]
             [:metabase-search/stage-ms {:caller "metabot", :stage "enrich"} #(<= 0 %)]
             [:metabase-search/stage-ms {:caller "metabot", :stage "queue"} #(<= 0 %)]]
            @counted))))

(deftest permit-wait-histogram-test
  (mt/with-prometheus-system! [_ system]
    (is (true? (instrumentation/with-permit-wait (constantly true))))
    (is (false? (instrumentation/with-permit-wait (constantly false))))
    (is (thrown? InterruptedException
                 (instrumentation/with-permit-wait #(throw (InterruptedException.)))))
    (doseq [outcome ["acquired" "timeout" "interrupted"]]
      (is (= 1.0 (:count (mt/metric-value system :metabase-search/permit-wait-ms
                                          {:outcome outcome})))))))

(deftest stage-error-span-test
  (tracing.tu/with-span-exporter [exporter]
    (mt/with-dynamic-fn-redefs [tracing/group-enabled? (fn [group] (= group :search))]
      (is (thrown-with-msg? Exception #"failed"
                            (instrumentation/with-stage (search-context :search.engine/appdb) :rank
                              #(throw (ex-info "failed" {})))))
      (is (=? [{:name "search.rank", :attrs {"search.outcome" "error"}}]
              (tracing.tu/finished-spans exporter))))))

(deftest reporter-failure-preserves-search-outcome-test
  (let [page    {:data []}
        failure (ex-info "Search failed" {})]
    (mt/with-dynamic-fn-redefs [analytics/observe! (fn [& _] (throw (ex-info "Reporter failed" {})))]
      (is (identical? page (instrumentation/with-operation :api (constantly page))))
      (is (identical? failure (try (instrumentation/with-operation :api #(throw failure))
                                   (catch Exception e e))))
      (is (true? (instrumentation/with-permit-wait (constantly true)))))))
