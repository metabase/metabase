(ns metabase.search.instrumentation-test
  (:require
   [clojure.test :refer [deftest is]]
   [metabase.analytics-interface.core :as analytics]
   [metabase.search.instrumentation :as instrumentation]
   [metabase.test :as mt]
   [metabase.tracing.core :as tracing]
   [metabase.tracing.test-util :as tracing.tu]))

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

(deftest stage-histograms-test
  (mt/with-prometheus-system! [_ system]
    (analytics/clear! :metabase-search/stage-duration-ms)
    (analytics/clear! :metabase-search/stage-rows)
    (doseq [[engine label] [[:search.engine/appdb "appdb"]
                            [:search.engine/fulltext "appdb"]
                            [:search.engine/in-place "in-place"]
                            [:search.engine/semantic "semantic"]
                            [:search.engine/user-input "unknown"]]]
      (let [ctx    (search-context engine)
            labels {:engine label, :stage "rank"}]
        (is (= [1 2] (instrumentation/with-stage ctx :rank (constantly [1 2]))))
        (is (pos? (:count (mt/metric-value system :metabase-search/stage-duration-ms
                                           (assoc labels :outcome "success")))))
        (is (pos? (:sum (mt/metric-value system :metabase-search/stage-rows labels))))))
    (let [failure (ex-info "failed" {})
          labels {:engine "appdb", :stage "page", :outcome "error"}]
      (is (identical? failure (try (instrumentation/with-stage (search-context :search.engine/appdb) :page
                                     #(throw failure))
                                   (catch Exception e e))))
      (is (= 1.0 (:count (mt/metric-value system :metabase-search/stage-duration-ms labels)))))))

(deftest rejected-stage-test
  (mt/with-prometheus-system! [_ system]
    (let [failure (ex-info "Invalid date filter" {:status-code 400})]
      (is (identical? failure (try (instrumentation/with-stage (search-context :search.engine/appdb) :query
                                     #(throw failure))
                                   (catch Exception e e))))
      (is (= 1.0 (:count (mt/metric-value system :metabase-search/stage-duration-ms
                                          {:engine "appdb", :stage "query", :outcome "rejected"})))))))

(deftest stage-error-span-test
  (tracing.tu/with-span-exporter [exporter]
    (mt/with-dynamic-fn-redefs [tracing/group-enabled? (fn [group] (= group :search))]
      (is (thrown-with-msg? Exception #"failed"
                            (instrumentation/with-stage (search-context :search.engine/appdb) :rank
                              #(throw (ex-info "failed" {})))))
      (is (=? [{:name "search.rank", :attrs {"search.outcome" "error"}}]
              (tracing.tu/finished-spans exporter))))))

(deftest model-set-does-not-count-rows-test
  (mt/with-prometheus-system! [_ system]
    (analytics/clear! :metabase-search/stage-duration-ms)
    (analytics/clear! :metabase-search/stage-rows)
    (let [labels {:engine "appdb", :stage "model-set"}]
      (is (= #{"card" "dashboard"}
             (instrumentation/with-stage (search-context :search.engine/appdb) :model-set
               (constantly #{"card" "dashboard"}))))
      (is (= 1.0 (:count (mt/metric-value system :metabase-search/stage-duration-ms
                                          (assoc labels :outcome "success")))))
      (is (zero? (:count (mt/metric-value system :metabase-search/stage-rows labels)))))))

(deftest reporter-failure-preserves-search-outcome-test
  (let [ctx     (search-context :search.engine/appdb)
        page    {:data []}
        failure (ex-info "Search failed" {})]
    (mt/with-dynamic-fn-redefs [analytics/observe! (fn [& _] (throw (ex-info "Reporter failed" {})))]
      (is (identical? page (instrumentation/with-stage ctx :page (constantly page))))
      (is (identical? failure (try (instrumentation/with-stage ctx :page #(throw failure))
                                   (catch Exception e e)))))))
