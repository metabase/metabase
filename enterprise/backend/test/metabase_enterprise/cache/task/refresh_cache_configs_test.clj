(ns metabase-enterprise.cache.task.refresh-cache-configs-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.cache.task.refresh-cache-configs-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [malli.core :as mc]
   [medley.core :as m]
   [metabase-enterprise.cache.task.refresh-cache-configs :as task.cache]
   [metabase.app-db.core :as mdb]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.info :as lib.schema.info]
   [metabase.premium-features.core :as premium-features]
   [metabase.query-processor.card :as qp.card]
   [metabase.query-processor.middleware.process-userland-query :as process-userland-query]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.util :as qp.util]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.task.test-util :as task.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2])
  (:import
   (metabase_enterprise.cache.task.refresh_cache_configs Cache)))

(use-fixtures :once (fixtures/initialize :db :test-users))

(set! *warn-on-reflection* true)

(def ^:private date-tag-id
  "The `:id` of the template tag in [[parameterized-native-query]], and so of the parameter the Card declares for it --
  the id a client sends when giving that parameter a value."
  "04ae45bd-f8fd-4e8d-9bc6-a9737f231a50")

(defn- parameterized-native-query
  "A native query with an optional template tag"
  []
  {:database (mt/id)
   :type     :native
   :native   {:template-tags {"date" {:id           date-tag-id
                                      :name         "date"
                                      :display-name "Check-In Date"
                                      :type         :text}}
              :query "SELECT count(*) FROM CHECKINS [[WHERE date = {{date}}]]"}})

(defn run-query-for-card-id
  [card-id parameters]
  (mt/as-admin
    (qp.card/process-query-for-card
     (t2/select-one :model/Card :id card-id) :api
     :parameters parameters
     :make-run (constantly
                (fn [query info]
                  (qp/process-query (qp/userland-query (assoc query :info info))))))))

(defn run-query-for-dashcard
  [card-id dashboard-id dashcard-id parameters]
  (mt/as-admin
    (qp.card/process-query-for-card
     (t2/select-one :model/Card :id card-id) :api
     :dashboard-id dashboard-id
     :dashcard (t2/select-one :model/DashboardCard :id dashcard-id)
     :parameters parameters
     :make-run (constantly
                (fn [query info]
                  (qp/process-query (qp/userland-query (assoc query :info info))))))))

(defn- most-recent-cache-entry
  []
  (t2/select-one :model/QueryCache {:order-by [[:updated_at :desc]] :limit 1}))

(defn- delete-cache-entry!
  [entry]
  (t2/delete! :model/QueryCache :query_hash (:query_hash entry)))

(defn- expire-cache-entry!
  "Manually expire a cache entry by setting its updated_at back by 24 hours"
  [cache-entry]
  (t2/update! :model/QueryCache :query_hash (:query_hash cache-entry)
              (update cache-entry :updated_at #(t/minus % (t/days 1)))))

(defn- expire-most-recent-cache-entry!
  []
  (expire-cache-entry! (most-recent-cache-entry)))

(defn- query-execution-defaults
  [query]
  {:hash          (qp.util/query-hash query)
   :cache_hash    (qp.util/query-hash query)
   :running_time  1
   :result_rows   1
   :native        false
   :is_sandboxed  false
   :executor_id   nil
   :card_id       nil
   :dashboard_id  nil
   :context       :question
   :parameterized false
   :started_at    (t/offset-date-time)})

(deftest schedule-cache-config->card-ids-test
  (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Dashboard"}
                 :model/Card {card-id-1 :id} {:name "Cached card 1"
                                              :dataset_query {:database (mt/id), :type :native, :native {:query "SELECT 1;"}}}
                 :model/Card {card-id-2 :id} {:name "Cached card 2"
                                              :dataset_query {:database (mt/id), :type :native, :native {:query "SELECT 1;"}}}
                 :model/DashboardCard {} {:dashboard_id dashboard-id
                                          :card_id      card-id-1}
                 :model/DashboardCard {} {:dashboard_id dashboard-id
                                          :card_id      card-id-2}
                 :model/DashboardCard {} {:dashboard_id dashboard-id
                                          :card_id      card-id-2}
                 :model/DashboardCard {} {:dashboard_id dashboard-id
                                          :card_id      card-id-2}]
    (testing "Returns the card ID directly for a question cache config"
      (is (= [card-id-1] (@#'task.cache/schedule-cache-config->card-ids {:model_id card-id-1 :model "question"}))))
    (testing "Fetches card IDs associated with a dashboard cache config"
      (is (= [card-id-1 card-id-2] (@#'task.cache/schedule-cache-config->card-ids {:model_id dashboard-id :model "dashboard"}))))))

(deftest scheduled-queries-to-rerun-test
  (mt/with-premium-features #{:cache-granular-controls :cache-preemptive}
    (testing "Given a card, we rerun a limited number of variations of the card's query"
      (binding [qp.util/*execute-async?*             false
                task.cache/*run-cache-refresh-async* false]
        (mt/with-temp [:model/Card {card-id :id} {:name          "Cached card"
                                                  :dataset_query (parameterized-native-query)}]
          (let [param-val-1 "2024-12-01"
                params-1    [{:id     date-tag-id
                              :type   :text
                              :target [:variable [:template-tag "date"]]
                              :value  param-val-1}]
                param-val-2 "2024-12-02"
                params-2    [{:id     date-tag-id
                              :type   :text
                              :target [:variable [:template-tag "date"]]
                              :value  param-val-2}]
                to-rerun    #(@#'task.cache/scheduled-queries-to-rerun card-id (t/minus (t/offset-date-time) (t/minutes 10)))
                param-vals  #(-> % :parameters first :value)]
            ;; Sanity check that the query actually runs
            (is (= [[1000]] (mt/rows (run-query-for-card-id card-id []))))
            (is (= 1 (count (to-rerun))))
            (run-query-for-card-id card-id params-1)
            (is (= [nil param-val-1] (map param-vals (to-rerun))))
            (run-query-for-card-id card-id params-2)
            (is (= [nil param-val-1 param-val-2] (map param-vals (to-rerun))))
            (testing "Running a parameterized query again bumps it up in the result list, but base query comes first"
              (run-query-for-card-id card-id params-2)
              (is (= [nil param-val-2 param-val-1] (map param-vals (to-rerun)))))
            (testing "Only base query + *parameterized-queries-to-rerun-per-card* queries are returned"
              (binding [task.cache/*parameterized-queries-to-rerun-per-card* 1]
                (is (= [nil param-val-2] (map param-vals (to-rerun))))))))))))

(deftest scheduled-base-query-to-rerun-edge-cases-test
  (let [query {:database (mt/id), :type :native, :native {:query "SELECT 1;"}}]
    (mt/with-temp [:model/Card {card-id :id} {:name "Cached card"
                                              :dataset_query query}
                   :model/Query {} {:query_hash (qp.util/query-hash query)
                                    :average_execution_time 1
                                    :query {}}]
      (testing "Happy path: we find the query and card ID for a query to rerun"
        (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query) {:card_id card-id})]
          (is (= {:query {} :card-id card-id}
                 (@#'task.cache/scheduled-base-query-to-rerun card-id)))))
      (testing "We don't rerun a query execution older than 30 days"
        (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query)
                                                       {:started_at (t/minus (t/offset-date-time) (t/days 31))})]
          (is (nil? (@#'task.cache/scheduled-base-query-to-rerun card-id)))))
      (testing "We rerun the query of a cache refresh query execution, so the refresh goes on without views"
        (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query) {:card_id card-id
                                                                                         :context :cache-refresh})]
          (is (= {:query {} :card-id card-id}
                 (@#'task.cache/scheduled-base-query-to-rerun card-id)))))
      (testing "We don't rerun a query execution that ran the card as a dynamic goal"
        (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query) {:card_id card-id
                                                                                         :context :dynamic-goal})]
          (is (nil? (@#'task.cache/scheduled-base-query-to-rerun card-id)))))
      (testing "We don't rerun an errored query execution"
        (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query) {:error "Error"})]
          (is (nil? (@#'task.cache/scheduled-base-query-to-rerun card-id)))))
      (testing "We don't rerun a sandboxed query execution"
        (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query) {:is_sandboxed true})]
          (is (nil? (@#'task.cache/scheduled-base-query-to-rerun card-id)))))
      (testing "We don't rerun a parameterized query execution"
        (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query) {:parameterized true})]
          (is (nil? (@#'task.cache/scheduled-base-query-to-rerun card-id))))))))

(def ^:private non-view-contexts
  "Every query execution context but those of views of a Card or its Dashboard and of cache refreshes."
  (remove #{:question :dashboard :public-question :public-dashboard :embedded-question :embedded-dashboard
            :cache-refresh}
          (mc/children (mr/resolve-schema ::lib.schema.info/context))))

(deftest queries-to-rerun-come-from-views-test
  (let [mp          (mt/metadata-provider)
        view-query  (lib/native-query mp "SELECT 'view query'")
        other-query (lib/native-query mp "SELECT 'other query'")
        now         (t/offset-date-time)
        execution   (fn [query card-id context parameterized? minutes-ago]
                      (merge (query-execution-defaults query)
                             {:card_id       card-id
                              :context       context
                              :parameterized parameterized?
                              :cache_hit     true
                              :started_at    (t/minus now (t/minutes minutes-ago))}))]
    (mt/with-temp [:model/Card {card-id :id} {:name "Cached card" :dataset_query view-query}
                   :model/Query {} {:query_hash             (qp.util/query-hash view-query)
                                    :average_execution_time 1
                                    :query                  {:marker "view"}}
                   :model/Query {} {:query_hash             (qp.util/query-hash other-query)
                                    :average_execution_time 1
                                    :query                  {:marker "other"}}
                   :model/QueryCache {} {:query_hash (qp.util/query-hash view-query)
                                         :updated_at (t/minus now (t/days 1))
                                         :results    (.getBytes "cache contents" "UTF-8")}
                   :model/QueryCache {} {:query_hash (qp.util/query-hash other-query)
                                         :updated_at (t/minus now (t/days 1))
                                         :results    (.getBytes "cache contents" "UTF-8")}]
      (doseq [parameterized? [false true]
              context        non-view-contexts]
        (testing (format "A %s %s run after a view" (if parameterized? "parameterized" "unparameterized") context)
          (mt/with-temp [:model/QueryExecution {} (execution view-query card-id :question parameterized? 10)
                         :model/QueryExecution {} (execution other-query card-id context parameterized? 5)]
            (testing "doesn't change the queries a schedule refresh reruns"
              (is (= [{:marker "view"}]
                     (@#'task.cache/scheduled-queries-to-rerun card-id (t/minus now (t/hours 1))))))
            (testing "isn't rerun by a duration refresh"
              (is (= [{:marker "view"}]
                     (map :query (@#'task.cache/duration-queries-to-rerun-for
                                  [{:model "question" :model_id card-id :config {:duration 1 :unit "hours"}}]
                                  parameterized?)))))))))))

(deftest scheduled-parameterized-queries-to-rerun-edge-cases-test
  (let [query {:database (mt/id), :type :native, :native {:query "SELECT 1;"}}]
    (mt/with-temp [:model/Card {card-id :id} {:name "Cached card"
                                              :dataset_query query}
                   :model/Query {} {:query_hash (qp.util/query-hash query)
                                    :average_execution_time 1
                                    :query {}}]
      (let [rerun-cutoff (t/minus (t/offset-date-time) (t/days 7))]
        (testing "Happy path: we find the query and card ID for a parameterized query to rerun"
          (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query)
                                                         {:card_id card-id
                                                          :parameterized true
                                                          :started_at (t/plus rerun-cutoff (t/days 1))})]
            (is (= [{:query {} :card-id card-id}]
                   (@#'task.cache/scheduled-parameterized-queries-to-rerun card-id rerun-cutoff)))))
        (testing "We don't rerun a query execution older than the provided cutoff"
          (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query)
                                                         {:card_id card-id
                                                          :parameterized true
                                                          :started_at (t/minus rerun-cutoff (t/days 1))})]
            (is (= [] (@#'task.cache/scheduled-parameterized-queries-to-rerun card-id rerun-cutoff)))))
        (testing "We don't rerun a cache refresh query execution"
          (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query)
                                                         {:card_id card-id
                                                          :parameterized true
                                                          :started_at (t/minus rerun-cutoff (t/days 1))
                                                          :context :cache-refresh})]
            (is (= [] (@#'task.cache/scheduled-parameterized-queries-to-rerun card-id rerun-cutoff)))))
        (testing "We don't rerun an errored query execution"
          (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query)
                                                         {:card_id card-id
                                                          :parameterized true
                                                          :started_at (t/minus rerun-cutoff (t/days 1))
                                                          :error "Error"})]
            (is (= [] (@#'task.cache/scheduled-parameterized-queries-to-rerun card-id rerun-cutoff)))))
        (testing "We don't rerun a sandboxed query execution"
          (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query)
                                                         {:card_id card-id
                                                          :parameterized true
                                                          :started_at (t/minus rerun-cutoff (t/days 1))
                                                          :is_sandboxed true})]
            (is (= [] (@#'task.cache/scheduled-parameterized-queries-to-rerun card-id rerun-cutoff)))))
        (testing "We don't rerun a non-parameterized query execution"
          (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query)
                                                         {:card_id card-id
                                                          :parameterized false
                                                          :started_at (t/minus rerun-cutoff (t/days 1))})]
            (is (= [] (@#'task.cache/scheduled-parameterized-queries-to-rerun card-id rerun-cutoff)))))))))

(deftest duration-queries-to-rerun-test
  (mt/with-premium-features #{:cache-granular-controls :cache-preemptive}
    (testing "We refresh expired :duration caches for queries that were run at least once in the last caching duration"
      (binding [qp.util/*execute-async?*             false
                task.cache/*run-cache-refresh-async* false]
        (mt/with-temp [:model/Card {card-id :id} {:name          "Cached card"
                                                  :dataset_query (parameterized-native-query)}
                       :model/CacheConfig _ {:model                 "question"
                                             :model_id              card-id
                                             :strategy              :duration
                                             :refresh_automatically true
                                             :config                {:unit "hours" :duration 1}}]
          (let [param-val-1 "2024-12-01"
                params-1    [{:id     date-tag-id
                              :type   :text
                              :target [:variable [:template-tag "date"]]
                              :value  param-val-1}]
                param-val-2 "2024-12-02"
                params-2    [{:id     date-tag-id
                              :type   :text
                              :target [:variable [:template-tag "date"]]
                              :value  param-val-2}]
                to-rerun    (fn [card-id]
                              (let [queries (@#'task.cache/duration-queries-to-rerun)]
                                (filter #(= (:card-id %) card-id) queries)))
                param-vals  #(-> % :query :parameters first :value)]
            ;; Starting state: no cache entries exist for the query, so nothing to rerun
            (is (= [] (to-rerun card-id)))
            ;; After running the nonparameterized query once, a cache entry is created but not rerunnable yet
            (is (= [[1000]] (mt/rows (run-query-for-card-id card-id []))))
            (is (=? [] (to-rerun card-id)))
            ;; Manually 'expire' the cache entry. Now the query is detected as rerunnable!
            (expire-most-recent-cache-entry!)
            (is (=? [{:card-id card-id}] (to-rerun card-id)))
            ;; Run a parameterized query. A new cache entry is created but not rerunnable yet.
            (is (= [[0]] (mt/rows (run-query-for-card-id card-id params-1))))
            (is (= [nil] (map param-vals (to-rerun card-id))))
            ;; Manually 'expire' the cache entry for the parameterized query. The cache entry is still not rerunnable,
            ;; because we only rerun parameterized queries if they've had a *cache hit* within the most recent caching
            ;; period.
            (expire-most-recent-cache-entry!)
            (is (= [nil] (map param-vals (to-rerun card-id))))
            ;; Run the parameterized query twice: once to refresh the cache, then again to generate a cache hit.
            (is (= [[0]] (mt/rows (run-query-for-card-id card-id params-1))))
            (is (= [[0]] (mt/rows (run-query-for-card-id card-id params-1))))
            ;; Manually 'expire' the cache entry again. Now the cache entry is rerunnable!
            (expire-most-recent-cache-entry!)
            (is (= [nil param-val-1] (map param-vals (to-rerun card-id))))
            ;; Run a different parameterized query thrice, to generate a cache entry and two cache hits
            (is (= [[0]] (mt/rows (run-query-for-card-id card-id params-2))))
            (is (= [[0]] (mt/rows (run-query-for-card-id card-id params-2))))
            (is (= [[0]] (mt/rows (run-query-for-card-id card-id params-2))))
            (expire-most-recent-cache-entry!)
            (is (= [nil param-val-2 param-val-1] (map param-vals (to-rerun card-id))))
            (testing "Only base query + *parameterized-queries-to-rerun-per-card* queries are returned"
              (binding [task.cache/*parameterized-queries-to-rerun-per-card* 1]
                (is (= [nil param-val-2] (map param-vals (to-rerun card-id))))))))))))

(deftest duration-base-queries-to-rerun-edge-cases-test
  (let [query-1            {:database (mt/id), :type "native", :native {:query "SELECT * FROM x"}}
        query-2            {:database (mt/id), :type "native", :native {:query "SELECT * FROM y"}}
        query-1-cache-hash (qp.util/query-hash query-1)
        query-2-cache-hash (qp.util/query-hash query-2)]
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Dashboard"}
                   :model/Card {card-id-1 :id} {:name "Cached card 1"
                                                :dataset_query query-1}
                   :model/Card {card-id-2 :id} {:name "Cached card 2"
                                                :dataset_query query-2}
                   :model/DashboardCard {} {:dashboard_id dashboard-id
                                            :card_id      card-id-1}
                   :model/DashboardCard {} {:dashboard_id dashboard-id
                                            :card_id      card-id-2}
                   :model/Query {} {:query_hash (qp.util/query-hash query-1)
                                    :average_execution_time 1
                                    :query query-1}
                   ;; The actual queries don't matter for these tests; we just care about the hash being distinct
                   :model/Query {} {:query_hash (qp.util/query-hash query-2)
                                    :average_execution_time 1
                                    :query query-2}
                   :model/QueryCache {} {:query_hash (qp.util/query-hash query-1)
                                         :updated_at (t/minus (t/offset-date-time) (t/days 1))
                                         :results    (.getBytes "cache contents" "UTF-8")}
                   :model/QueryCache {} {:query_hash (qp.util/query-hash query-2)
                                         :updated_at (t/minus (t/offset-date-time) (t/days 1))
                                         :results    (.getBytes "cache contents" "UTF-8")}]
      (let [question-cache-config-1 {:model "question" :model_id card-id-1 :config {:duration 1 :unit "hours"}}
            question-cache-config-2 {:model "question" :model_id card-id-2 :config {:duration 1 :unit "hours"}}
            dashboard-cache-config  {:model "dashboard" :model_id dashboard-id :config {:duration 1 :unit "hours"}}
            query-1-rerun-def       {:query query-1 :card-id card-id-1 :dashboard-id nil :count 1 :cache-hash (vec query-1-cache-hash)}
            query-2-rerun-def       {:query query-2 :card-id card-id-2 :dashboard-id nil :count 1 :cache-hash (vec query-2-cache-hash)}]
        (testing "Happy path: we find all queries and card IDs that should be rerun"
          (testing "Cache configs on cards"
            (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query-1)
                                                           {:card_id card-id-1})]
              (is (= [query-1-rerun-def]
                     (->> (@#'task.cache/duration-queries-to-rerun-for [question-cache-config-1] false)
                          (map #(update % :cache-hash vec)))))
              (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query-2)
                                                             {:card_id card-id-2})]
                (is (= (->> [query-1-rerun-def query-2-rerun-def]
                            (sort-by :card-id))
                       (->> (@#'task.cache/duration-queries-to-rerun-for [question-cache-config-1 question-cache-config-2] false)
                            (map #(update % :cache-hash vec))
                            (sort-by :card-id)))))))
          (testing "Cache configs on dashboards"
            (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query-1)
                                                           {:card_id card-id-1 :dashboard_id dashboard-id})
                           :model/QueryExecution {} (merge (query-execution-defaults query-2)
                                                           {:card_id card-id-2 :dashboard_id dashboard-id})]
              (is (= (->> [(assoc query-1-rerun-def :dashboard-id dashboard-id)
                           (assoc query-2-rerun-def :dashboard-id dashboard-id)]
                          (sort-by :card-id))
                     (->> (@#'task.cache/duration-queries-to-rerun-for [dashboard-cache-config] false)
                          (map #(update % :cache-hash vec))
                          (sort-by :card-id)))))))
        (testing "We don't rerun a query execution older than 30 days"
          (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query-1)
                                                         {:card_id card-id-1
                                                          :started_at (t/minus (t/offset-date-time) (t/days 32))})]
            (is (= [] (@#'task.cache/duration-queries-to-rerun-for [question-cache-config-1] false)))))
        (testing "We don't rerun an errored query execution"
          (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query-1)
                                                         {:card_id card-id-1
                                                          :error "Error"})]
            (is (= [] (@#'task.cache/duration-queries-to-rerun-for [question-cache-config-1] false)))))
        (testing "We don't rerun a sandboxed query execution"
          (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query-1)
                                                         {:card_id card-id-1
                                                          :is_sandboxed true})]
            (is (= [] (@#'task.cache/duration-queries-to-rerun-for [question-cache-config-1] false)))))
        (testing "We don't rerun a parameterized query execution"
          (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query-1)
                                                         {:card_id card-id-1
                                                          :parameterized true})]
            (is (= [] (@#'task.cache/duration-queries-to-rerun-for [question-cache-config-1] false)))))))))

(deftest duration-base-queries-ignore-cache-refresh-executions-test
  (let [query            (lib/native-query (mt/metadata-provider) "SELECT * FROM x")
        query-cache-hash (qp.util/query-hash query)]
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Dashboard"}
                   :model/Card {card-id :id} {:name          "Cached card"
                                              :dataset_query query}
                   :model/DashboardCard {} {:dashboard_id dashboard-id
                                            :card_id      card-id}
                   :model/Query {} {:query_hash             query-cache-hash
                                    :average_execution_time 1
                                    :query                  query}
                   :model/QueryCache {} {:query_hash query-cache-hash
                                         :updated_at (t/minus (t/offset-date-time) (t/days 1))
                                         :results    (.getBytes "cache contents" "UTF-8")}
                   :model/QueryExecution {} (merge (query-execution-defaults query)
                                                   {:card_id      card-id
                                                    :dashboard_id dashboard-id
                                                    :context      :cache-refresh})]
      (testing "Cache refreshes are not uses of a query, so they do not make it rerun again"
        (is (= []
               (@#'task.cache/duration-queries-to-rerun-for
                [{:model "question" :model_id card-id :config {:duration 1 :unit "hours"}}]
                false)))
        (is (= []
               (@#'task.cache/duration-queries-to-rerun-for
                [{:model "dashboard" :model_id dashboard-id :config {:duration 1 :unit "hours"}}]
                false)))))))

(deftest duration-dashboard-queries-skip-cards-removed-from-dashboard-test
  (let [query            (lib/native-query (mt/metadata-provider) "SELECT * FROM x")
        query-cache-hash (qp.util/query-hash query)]
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Dashboard"}
                   :model/Card {card-id :id} {:name          "Cached card"
                                              :dataset_query query}
                   :model/Card {series-card-id :id} {:name          "Series card"
                                                     :dataset_query query}
                   :model/Query {} {:query_hash             query-cache-hash
                                    :average_execution_time 1
                                    :query                  query}
                   :model/QueryCache {} {:query_hash query-cache-hash
                                         :updated_at (t/minus (t/offset-date-time) (t/days 1))
                                         :results    (.getBytes "cache contents" "UTF-8")}
                   :model/QueryExecution {} (merge (query-execution-defaults query)
                                                   {:card_id card-id :dashboard_id dashboard-id})
                   :model/QueryExecution {} (merge (query-execution-defaults query)
                                                   {:card_id series-card-id :dashboard_id dashboard-id})]
      (let [cache-configs [{:model "dashboard" :model_id dashboard-id :config {:duration 1 :unit "hours"}}]
            rerun-card-ids #(set (map :card-id (@#'task.cache/duration-queries-to-rerun-for cache-configs false)))]
        (testing "Cards no longer on dashboard are not rerun for its cache config"
          (is (= #{} (rerun-card-ids))))
        (testing "Cards on dashboard, directly or as series, are rerun"
          (mt/with-temp [:model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :card_id      card-id}
                         :model/DashboardCardSeries {} {:dashboardcard_id dashcard-id
                                                        :card_id          series-card-id}]
            (is (= #{card-id series-card-id} (rerun-card-ids)))))))))

(deftest duration-parameterized-queries-to-rerun-edge-cases-test
  (let [query-1            {:database (mt/id), :type "native", :native {:query "SELECT * FROM x"}}
        query-2            {:database (mt/id), :type "native", :native {:query "SELECT * FROM y"}}
        query-1-cache-hash (qp.util/query-hash query-1)
        query-2-cache-hash (qp.util/query-hash query-2)]
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Dashboard"}
                   :model/Card {card-id-1 :id} {:name "Cached card 1"
                                                :dataset_query query-1}
                   :model/Card {card-id-2 :id} {:name "Cached card 2"
                                                :dataset_query query-2}
                   :model/DashboardCard {} {:dashboard_id dashboard-id
                                            :card_id      card-id-1}
                   :model/DashboardCard {} {:dashboard_id dashboard-id
                                            :card_id      card-id-2}
                   :model/Query {} {:query_hash (qp.util/query-hash query-1)
                                    :average_execution_time 1
                                    :query query-1}
                   ;; The actual queries don't matter for these tests; we just care about the hash being distinct
                   :model/Query {} {:query_hash (qp.util/query-hash query-2)
                                    :average_execution_time 1
                                    :query query-2}
                   :model/QueryCache {} {:query_hash (qp.util/query-hash query-1)
                                         :updated_at (t/minus (t/offset-date-time) (t/days 1))
                                         :results    (.getBytes "cache contents" "UTF-8")}
                   :model/QueryCache {} {:query_hash (qp.util/query-hash query-2)
                                         :updated_at (t/minus (t/offset-date-time) (t/days 1))
                                         :results    (.getBytes "cache contents" "UTF-8")}]
      (let [question-cache-config-1 {:model "question" :model_id card-id-1 :config {:duration 1 :unit "hours"}}
            question-cache-config-2 {:model "question" :model_id card-id-2 :config {:duration 1 :unit "hours"}}
            dashboard-cache-config  {:model "dashboard" :model_id dashboard-id :config {:duration 1 :unit "hours"}}
            query-1-rerun-def       {:query query-1 :card-id card-id-1 :dashboard-id nil :count 1 :cache-hash (vec query-1-cache-hash)}
            query-2-rerun-def       {:query query-2 :card-id card-id-2 :dashboard-id nil :count 1 :cache-hash (vec query-2-cache-hash)}]
        (testing "Happy path: we find all parameterized queries and card IDs that should be rerun"
          (testing "Cache configs on cards"
            (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query-1)
                                                           {:card_id card-id-1
                                                            :cache_hit true
                                                            :parameterized true})]
              (is (= [query-1-rerun-def]
                     (->> (@#'task.cache/duration-queries-to-rerun-for [question-cache-config-1] true)
                          (map #(update % :cache-hash vec)))))
              (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query-2)
                                                             {:card_id card-id-2
                                                              :cache_hit true
                                                              :parameterized true})]
                (is (= (->> [query-1-rerun-def query-2-rerun-def]
                            (sort-by :card-id))
                       (->> (@#'task.cache/duration-queries-to-rerun-for [question-cache-config-1 question-cache-config-2] true)
                            (map #(update % :cache-hash vec))
                            (sort-by :card-id)))))))
          (testing "Cache configs on dashboards"
            (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query-1)
                                                           {:card_id card-id-1
                                                            :dashboard_id dashboard-id
                                                            :cache_hit true
                                                            :parameterized true})
                           :model/QueryExecution {} (merge (query-execution-defaults query-2)
                                                           {:card_id card-id-2
                                                            :dashboard_id dashboard-id
                                                            :cache_hit true
                                                            :parameterized true})]
              (is (= (->> [(assoc query-1-rerun-def :dashboard-id dashboard-id)
                           (assoc query-2-rerun-def :dashboard-id dashboard-id)]
                          (sort-by :card-id))
                     (->> (@#'task.cache/duration-queries-to-rerun-for [dashboard-cache-config] true)
                          (map #(update % :cache-hash vec))
                          (sort-by :card-id)))))))
        (testing "We don't rerun a query execution older than 30 days"
          (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query-1)
                                                         {:card_id card-id-1
                                                          :cache_hit true
                                                          :started_at (t/minus (t/offset-date-time) (t/days 32))})]
            (is (= [] (@#'task.cache/duration-queries-to-rerun-for [question-cache-config-1] true)))))
        (testing "We don't rerun an errored query execution"
          (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query-1)
                                                         {:card_id card-id-1
                                                          :cache_hit true
                                                          :error "Error"})]
            (is (= [] (@#'task.cache/duration-queries-to-rerun-for [question-cache-config-1] true)))))
        (testing "We don't rerun a sandboxed query execution"
          (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query-1)
                                                         {:card_id card-id-1
                                                          :cache_hit true
                                                          :is_sandboxed true})]
            (is (= [] (@#'task.cache/duration-queries-to-rerun-for [question-cache-config-1] true)))))
        (testing "We don't rerun a non parameterized query execution"
          (mt/with-temp [:model/QueryExecution {} (merge (query-execution-defaults query-1)
                                                         {:card_id card-id-1
                                                          :cache_hit true
                                                          :parameterized false})]
            (is (= [] (@#'task.cache/duration-queries-to-rerun-for [question-cache-config-1] true)))))))))

(defn- compare-query-results
  "Compares a normal query result with a query result generated after a preemptive caching job runs, and asserts
  that all relevant fields are the same."
  [original-result cached-result]
  (let [clean-col    #(dissoc % :lib/source-uuid :lib/source_uuid)
        clean-result (fn [result]
                       (-> result
                           (dissoc :running_time :average_execution_time :started_at :cached)
                           (update-in [:data :cols] #(mapv clean-col %))
                           (update-in [:data :results_metadata :columns] #(mapv clean-col %))
                           (m/dissoc-in [:json_query :cache-strategy])))]
    (is (= (clean-result original-result)
           (clean-result cached-result)))))

(defn- testing-queries
  "Queries, parameters, and expected results that we should use to test preemptive caching e2e"
  []
  [{:label "non-parameterized native query"
    :query (parameterized-native-query)
    :parameters []
    :result [[1000]]}
   {:label "parameterized native query"
    :query (parameterized-native-query)
    :parameters [{:id date-tag-id
                  :type  :text
                  :target [:variable [:template-tag "date"]]
                  :value  "2014-05-31"}]
    :result [[2]]}
   {:label "mbql query"
    :query (mt/mbql-query venues {:aggregation [[:count]]})
    :parameters []
    :result [[100]]}])

(deftest refresh-schedule-cache-card-e2e-test
  (mt/with-premium-features #{:cache-granular-controls :cache-preemptive}
    (testing "Do we successfully execute a refresh query for a :schedule cache config on a card?\n"
      (binding [qp.util/*execute-async?*             false
                task.cache/*run-cache-refresh-async* false]
        (doseq [{:keys [label query parameters result]} (testing-queries)]
          (testing (format "\nTesting with %s:" label)
            (mt/with-temp [:model/Card {card-id :id} {:name "Cached card"
                                                      :dataset_query query}
                           :model/CacheConfig _ {:model "question"
                                                 :model_id card-id
                                                 :strategy :schedule
                                                 :refresh_automatically true
                                                 :next_run_at nil
                                                 :config {:schedule "0 0 * * * ?"}}]
              ;; Run card once to populate cache
              (let [original-result (run-query-for-card-id card-id parameters)]
                (is (= result (mt/rows original-result)))
                (let [original-cache-entry (most-recent-cache-entry)]
                  (try
                    (is (= 1 (:schedule-refreshed (@#'task.cache/refresh-cache-configs!))))
                    (@#'task.cache/refresh-cache-configs!)
                    (let [refreshed-cache-entry (most-recent-cache-entry)
                          cached-result (run-query-for-card-id card-id parameters)]
                      (is (t/before? (:updated_at original-cache-entry) (:updated_at refreshed-cache-entry)))
                      (is (= (vec (:query_hash original-cache-entry)) (vec (:query_hash refreshed-cache-entry))))
                      (compare-query-results original-result cached-result))
                    (finally
                      (delete-cache-entry! original-cache-entry))))))))))))

(deftest refresh-schedule-cache-dashboard-e2e-test
  (mt/with-premium-features #{:cache-granular-controls :cache-preemptive}
    (testing "Do we successfully execute a refresh query for a :schedule cache config on a dashboard?\n"
      (binding [qp.util/*execute-async?*             false
                task.cache/*run-cache-refresh-async* false]
        (doseq [{:keys [label query parameters result]} (testing-queries)]
          (testing (format "\nTesting with %s:" label)
            (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                           :model/Card {card-id :id} {:name "Cached card"
                                                      :dataset_query query}
                           :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                   :card_id      card-id}
                           :model/CacheConfig _ {:model "dashboard"
                                                 :model_id dashboard-id
                                                 :strategy :schedule
                                                 :refresh_automatically true
                                                 :next_run_at nil
                                                 :config {:schedule "0 0 * * * ?"}}]
              ;; Run card once to populate cache
              (let [original-result (run-query-for-dashcard card-id dashboard-id dashcard-id parameters)]
                (is (= result (mt/rows original-result)))
                (let [original-cache-entry (most-recent-cache-entry)]
                  (try
                    (is (= 1 (:schedule-refreshed (@#'task.cache/refresh-cache-configs!))))
                    (let [refreshed-cache-entry (most-recent-cache-entry)
                          cached-result (run-query-for-dashcard card-id dashboard-id dashcard-id parameters)]
                      (is (t/before? (:updated_at original-cache-entry) (:updated_at refreshed-cache-entry)))
                      (is (= (vec (:query_hash original-cache-entry)) (vec (:query_hash refreshed-cache-entry))))
                      (compare-query-results original-result cached-result))
                    (finally
                      (delete-cache-entry! original-cache-entry))))))))))))

(deftest refresh-schedule-cache-after-download-e2e-test
  (mt/with-premium-features #{:cache-granular-controls :cache-preemptive}
    (binding [task.cache/*run-cache-refresh-async* false]
      (doseq [model ["question" "dashboard"]]
        (testing (format "A %s view after a download and a refresh is served from the cache the refresh warmed" model)
          (mt/with-model-cleanup [[:model/QueryCache :updated_at] :model/QueryExecution]
            (mt/with-temp [:model/Card {card-id :id} {:name          "Cached card"
                                                      :dataset_query (lib/native-query (mt/metadata-provider)
                                                                                       "SELECT count(*) FROM venues")}
                           :model/Dashboard {dashboard-id :id} {}
                           :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                   :card_id      card-id}
                           :model/CacheConfig _ {:model                 model
                                                 :model_id              (if (= model "question") card-id dashboard-id)
                                                 :strategy              :schedule
                                                 :refresh_automatically true
                                                 :next_run_at           nil
                                                 :config                {:schedule "0 0 * * * ?"}}]
              (let [path  (if (= model "question")
                            (format "card/%d/query" card-id)
                            (format "dashboard/%d/dashcard/%d/card/%d/query" dashboard-id dashcard-id card-id))
                    view! #(mt/user-http-request :crowberto :post 202 path)]
                (view!)
                (mt/user-http-request :crowberto :post 200 (str path "/csv"))
                (process-userland-query/flush-execution-metadata!)
                (@#'task.cache/refresh-cache-configs!)
                (is (some? (:cached (view!))))))))))))

(deftest refresh-schedule-cache-uses-invalidated-at-cutoff-test
  ;; Regression for #78341.
  (binding [task.cache/*run-cache-refresh-async* false]
    (mt/with-temp [:model/Card {card-id :id} {:name          "Cached card"
                                              :dataset_query (parameterized-native-query)}]
      (let [created-at     (t/minus (t/offset-date-time) (t/days 30))
            invalidated-at (t/minus (t/offset-date-time) (t/hours 1))
            captured       (atom nil)
            capture-cutoff
            (fn [cache-config]
              (reset! captured ::not-called)
              (mt/with-dynamic-fn-redefs [task.cache/scheduled-queries-to-rerun
                                          (fn [_card-id cutoff]
                                            (reset! captured cutoff)
                                            [])]
                (@#'task.cache/refresh-schedule-cache! cache-config))
              @captured)]
        (testing "rerun-cutoff is the previous refresh (invalidated_at), not the config's created_at"
          (is (= invalidated-at
                 (capture-cutoff {:model          "question"
                                  :model_id       card-id
                                  :strategy       :schedule
                                  :created_at     created-at
                                  :invalidated_at invalidated-at}))))
        (testing "falls back to created_at when the config has never been invalidated (first run)"
          (is (= created-at
                 (capture-cutoff {:model          "question"
                                  :model_id       card-id
                                  :strategy       :schedule
                                  :created_at     created-at
                                  :invalidated_at nil}))))))))

(deftest refresh-duration-cache-card-e2e-test
  (mt/with-premium-features #{:cache-granular-controls :cache-preemptive}
    (testing "Do we successfully execute a refresh query for a :duration cache config on a card?\n"
      (binding [qp.util/*execute-async?*             false
                task.cache/*run-cache-refresh-async* false]
        (doseq [{:keys [label query parameters result]} (testing-queries)]
          (testing (format "\nTesting with %s:" label)
            (mt/with-temp [:model/Card {card-id :id} {:name "Cached card"
                                                      :dataset_query query}
                           :model/CacheConfig _ {:model "question"
                                                 :model_id card-id
                                                 :strategy :duration
                                                 :refresh_automatically true
                                                 :config {:unit "hours" :duration 1}}]
              ;; Run card once to populate cache
              (let [original-result (run-query-for-card-id card-id parameters)]
                (is (= result (mt/rows original-result)))
                ;; Run again to register a cache hit
                (is (= result (mt/rows (run-query-for-card-id card-id parameters))))
                (let [original-cache-entry (most-recent-cache-entry)]
                  (try
                    (is (= 0 (:duration-refreshed (@#'task.cache/refresh-cache-configs!))))
                    ;; Manually expire the existing cache entry. Now the cache should be refreshable
                    (expire-cache-entry! original-cache-entry)
                    (is (= 1 (:duration-refreshed (@#'task.cache/refresh-cache-configs!))))
                    (let [refreshed-cache-entry (most-recent-cache-entry)
                          cached-result (run-query-for-card-id card-id parameters)]
                      (compare-query-results original-result cached-result)
                      (is (t/before? (:updated_at original-cache-entry) (:updated_at refreshed-cache-entry)))
                      (is (= (vec (:query_hash original-cache-entry)) (vec (:query_hash refreshed-cache-entry)))))
                    (finally
                      (delete-cache-entry! original-cache-entry))))))))))))

(deftest refresh-duration-cache-dashboard-e2e-test
  (mt/with-premium-features #{:cache-granular-controls :cache-preemptive}
    (testing "Do we successfully execute a refresh query for a :duration cache config on a dashboard?\n"
      (binding [qp.util/*execute-async?* false
                task.cache/*run-cache-refresh-async* false]
        (doseq [{:keys [label query parameters result]} (testing-queries)]
          (testing (format "\nTesting with %s:" label)
            (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                           :model/Card {card-id :id} {:name "Cached card"
                                                      :dataset_query query}
                           :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                   :card_id      card-id}
                           :model/CacheConfig _ {:model "dashboard"
                                                 :model_id dashboard-id
                                                 :strategy :duration
                                                 :refresh_automatically true
                                                 :config {:unit "hours" :duration 1}}]
              ;; Run dashboard card once to populate cache
              (let [original-result (run-query-for-dashcard card-id dashboard-id dashcard-id parameters)]
                (is (= result (mt/rows original-result)))
                ;; Run again to register a cache hit
                (is (= result (mt/rows (run-query-for-dashcard card-id dashboard-id dashcard-id parameters))))
                (let [original-cache-entry (most-recent-cache-entry)]
                  (try
                    (is (= 0 (:duration-refreshed (@#'task.cache/refresh-cache-configs!))))
                    ;; Manually expire the existing cache entry. Now the cache should be refreshable
                    (expire-cache-entry! original-cache-entry)
                    (is (= 1 (:duration-refreshed (@#'task.cache/refresh-cache-configs!))))
                    (let [refreshed-cache-entry (most-recent-cache-entry)
                          cached-result (run-query-for-dashcard card-id dashboard-id dashcard-id parameters)]
                      (is (t/before? (:updated_at original-cache-entry) (:updated_at refreshed-cache-entry)))
                      (is (= (vec (:query_hash original-cache-entry)) (vec (:query_hash refreshed-cache-entry))))
                      (compare-query-results original-result cached-result))
                    (finally
                      (delete-cache-entry! original-cache-entry))))))))))))

(deftest refresh-task-skips-router-database-cards-test
  (mt/with-premium-features #{:cache-granular-controls :cache-preemptive}
    (testing "Cards on router databases are skipped by refresh-task"
      (binding [qp.util/*execute-async?*             false
                task.cache/*run-cache-refresh-async* false]
        (let [query {:database (mt/id), :type :native, :native {:query "SELECT 1;"}}]
          (mt/with-temp [:model/Card {card-id :id} {:name          "Card on router DB"
                                                    :database_id   (mt/id)
                                                    :dataset_query query}
                         :model/CacheConfig _       {:model                 "question"
                                                     :model_id              card-id
                                                     :strategy              :schedule
                                                     :refresh_automatically true
                                                     :next_run_at           nil
                                                     :config                {:schedule "0 0 * * * ?"}}]
            ;; Run the card once to populate the Query + QueryExecution tables
            (run-query-for-card-id card-id [])
            (mt/with-temp [:model/DatabaseRouter _ {:database_id    (mt/id)
                                                    :user_attribute "db_name"}]
              (let [process-query-calls (atom 0)]
                (mt/with-dynamic-fn-redefs [qp/process-query (fn [& _args]
                                                               (swap! process-query-calls inc)
                                                               {:status :failed})]
                  (@#'task.cache/refresh-cache-configs!)
                  (testing "process-query should not have been called for the router-DB card"
                    (is (= 0 @process-query-calls))))))))))))

(deftest cache-preemptive-feature-flag-test
  (testing "Sanity check that we are correctly enforcing the :cache-preemptive feature flags"
    (mt/with-temp [:model/Card {card-id :id} {:name "Cached card"
                                              :dataset_query (parameterized-native-query)}
                   :model/CacheConfig cc {:model "question"
                                          :model_id card-id
                                          :strategy :schedule
                                          :refresh_automatically true
                                          :config {:schedule "0 0 * * * ?"}}]
      (mt/with-premium-features #{}
        (let [call-count (atom 0)]
          (mt/with-dynamic-fn-redefs [task.cache/refresh-schedule-cache! (fn [_] (swap! call-count inc))
                                      task.cache/maybe-refresh-duration-caches! (fn [] (swap! call-count inc))]
            (@#'task.cache/refresh-cache-configs!)
            (is (= 0 @call-count))
            (mt/with-additional-premium-features #{:cache-preemptive}
              (t2/update! :model/CacheConfig :id (:id cc) (assoc cc :next_run_at nil))
              (is (true? (premium-features/enable-preemptive-caching?)))
              (@#'task.cache/refresh-cache-configs!)
              (is (= 2 @call-count)))))))))

(deftest refresh-job-runs-in-every-worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (let [scopes (atom #{})]
      (mt/with-dynamic-fn-redefs [task.cache/select-ready-to-run (fn [& _] (swap! scopes conj (mdb/worktree-id)) [])]
        (task.tu/execute-job! (Cache.)))
      (is (= #{mdb/default-worktree-id worktree-id} @scopes)))))
