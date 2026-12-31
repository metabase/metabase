(ns metabase.query-processor.middleware.reject-missing-required-filter-test
  {:clj-kondo/config '{:linters
                       ;; the tests of REST endpoints and of the rule stored in the app DB need app DB rows
                       {:discouraged-var {metabase.test/with-temp           {:level :off}
                                          toucan2.tools.with-temp/with-temp {:level :off}}
                        :deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.middleware.reject-missing-required-filter-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.analytics.prometheus :as prometheus]
   [metabase.driver.common.table-rows-sample :as table-rows-sample]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor :as qp]
   [metabase.query-processor.interface :as qp.i]
   [metabase.query-processor.pivot.test-util :as pivot.tu]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(def ^:private missing-filter-message
  #"Queries on Orders need a filter on Created At\.")

(defn- orders-rule-provider
  "A metadata provider where `orders` has a required filter on `created_at`, merged with `extra`."
  ([] (orders-rule-provider nil))
  ([extra]
   (lib.tu/merged-mock-metadata-provider
    (mt/metadata-provider)
    (merge-with into
                {:tables [{:id (mt/id :orders), :required-filter-field-id (mt/id :orders :created_at)}]}
                extra))))

(defn- process-written-query
  "Runs `query` against `mp` as an entry point runs a query that a person or an agent wrote."
  [mp query]
  (binding [qp.i/*check-required-filter* true]
    (qp/process-query (lib/query mp query))))

(defn- run [mp query]
  (mt/rows (process-written-query mp query)))

(defn- missing-filter-error [mp query]
  (try
    (process-written-query mp query)
    nil
    (catch clojure.lang.ExceptionInfo e
      e)))

(defn- rejected?
  "Whether running `query` against `mp` throws the error for a missing required filter."
  [mp query]
  (boolean (some->> (missing-filter-error mp query) ex-message (re-find missing-filter-message))))

(defn- created-at-filter []
  (mt/$ids orders [:> $created_at "1900-01-01"]))

(deftest ^:parallel new-query-shapes-test
  (let [mp (orders-rule-provider
            {:segments [{:id         1
                         :name       "Since 1900"
                         :table-id   (mt/id :orders)
                         :definition (let [mp (mt/metadata-provider)]
                                       (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                           (lib/filter (lib/> (lib.metadata/field mp (mt/id :orders :created_at))
                                                              "1900-01-01"))))}]})]
    (mt/with-current-user (mt/user->id :crowberto)
      (testing "a query on orders with no filter on created_at gets a 400 that names the Table and the field"
        (let [e (missing-filter-error mp (mt/mbql-query orders {:limit 1}))]
          (is (some->> e ex-message (re-find missing-filter-message)))
          (is (=? {:status-code 400
                   :table-id    (mt/id :orders)
                   :field-id    (mt/id :orders :created_at)}
                  (ex-data e)))))
      (testing "a first-stage filter on created_at satisfies the rule"
        (is (= 1 (count (run mp (mt/mbql-query orders {:filter (created-at-filter), :limit 1}))))))
      (testing "a segment that filters on created_at does not satisfy the rule: the check runs before segments expand"
        (is (rejected? mp (mt/mbql-query orders {:filter [:segment 1], :limit 1})))))))

(deftest ^:parallel no-rule-app-db-statement-test
  (testing "with no rule, the check runs no app DB statement"
    (mt/with-current-user (mt/user->id :rasta)
      (let [query       (mt/mbql-query orders {:limit 1})
            count-calls (fn []
                          (t2/with-call-count [call-count]
                            (qp/process-query query)
                            (call-count)))]
        (count-calls)
        (is (= (count-calls)
               (binding [qp.i/*check-required-filter* true]
                 (count-calls))))))))

(deftest ^:parallel query-built-by-metabase-test
  (testing "a query with a user runs without the filter unless an entry point turns the check on"
    (mt/with-current-user (mt/user->id :rasta)
      (let [mp (orders-rule-provider)]
        (is (= 1 (count (mt/rows (qp/process-query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                       (lib/limit 1)))))))))))

(deftest ^:parallel skip-inside-entry-point-test
  (testing "a query Metabase builds while it runs a user's query is not checked"
    (mt/with-current-user (mt/user->id :rasta)
      (let [mp (orders-rule-provider)]
        (binding [qp.i/*skip-required-filter-check* true]
          (is (= 1 (count (run mp (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                      (lib/limit 1)))))))))))

(deftest ^:parallel no-user-test
  (testing "a query with no user, such as sync, runs"
    (is (= 1 (count (run (orders-rule-provider) (mt/mbql-query orders {:limit 1})))))))

(deftest user-without-query-permission-test
  (testing "a user who can't build queries on orders gets the usual permission error, which does not name the field"
    (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data :unrestricted, :create-queries :no}}
      (let [mp (orders-rule-provider)]
        (mt/with-current-user (mt/user->id :rasta)
          (let [e (missing-filter-error mp (mt/mbql-query orders {:limit 1}))]
            (is (= "You do not have permissions to run this query." (ex-message e)))))))))

;;; ------------------------------------------ The rule stored in the app DB ------------------------------------------

(defn- do-with-orders-rule!
  "Runs `thunk` while the app DB row of `orders` has a required filter on `created_at`, set a minute ago. A Card's
  `created_at` comes from the app DB's clock and the rule's time from the JVM's, so a Card the test makes after this
  is created after the rule."
  [thunk]
  (mt/with-temp-vals-in-db :model/Table (mt/id :orders) {:required_filter_field_id (mt/id :orders :created_at)
                                                         :required_filter_set_at   (t/minus (t/offset-date-time)
                                                                                            (t/minutes 1))}
    (thunk)))

(deftest table-rows-sample-with-user-test
  (testing "sync's row sample runs on a Table with a rule while a user is bound, as on POST /api/table/:id/sync_schema"
    (do-with-orders-rule!
     (fn []
       (mt/with-current-user (mt/user->id :rasta)
         (let [table  (t2/select-one :model/Table :id (mt/id :orders))
               fields [(t2/select-one :model/Field :id (mt/id :orders :id))]]
           (is (= 10 (count (table-rows-sample/table-rows-sample table fields (constantly conj)
                                                                 {:limit 10}))))))))))

(defn- unfiltered-orders-query []
  (mt/mbql-query orders {:aggregation [[:count]], :breakout [$user_id], :limit 1}))

(defn- http-error [user endpoint request-body & query-params]
  (let [{:keys [status body]} (apply mt/user-http-request-full-response user :post endpoint request-body query-params)]
    {:status status
     :body   (cond-> body
               (string? body) json/decode+kw)}))

(defn- dataset-requests
  "The endpoint, request body and execution context of each dataset endpoint that runs `query`."
  [query]
  [["dataset"       query                                         "ad-hoc"]
   ["dataset/stats" query                                         "filter-stats"]
   ["dataset/pivot" (assoc query :pivot_rows [0] :pivot_cols [])  "ad-hoc"]
   ["dataset/csv"   {:query (json/encode query)}                  "csv-download"]])

(deftest dataset-endpoints-test
  (do-with-orders-rule!
   (fn []
     (let [query (unfiltered-orders-query)]
       (doseq [[endpoint body context] (conj (dataset-requests query)
                                             ["dataset/stats" query "filter-stats"])]
         (testing (str "POST /api/" endpoint " responds with a 400 and a message that names the Table and the field")
           (is (=? {:status 400
                    :body   {:status           "failed"
                             :context          context
                             :error            missing-filter-message
                             :error_is_curated true
                             :ex-data          {:status-code 400}
                             :row_count        0
                             :data             {:rows [], :cols []}}}
                   (http-error :crowberto endpoint body)))))))))

(deftest saved-content-and-value-lookups-test
  (do-with-orders-rule!
   (fn []
     (mt/with-temp [:model/Card      card      {:dataset_query (unfiltered-orders-query)}
                    :model/Dashboard dashboard {:parameters [{:id   "total", :slug "total"
                                                              :name "Total", :type :category}]}
                    :model/DashboardCard _     {:dashboard_id       (:id dashboard)
                                                :card_id            (:id card)
                                                :parameter_mappings [{:parameter_id "total"
                                                                      :card_id      (:id card)
                                                                      :target       [:dimension
                                                                                     [:field (mt/id :orders :total) nil]]}]}]
       (testing "POST /api/card/:id/query runs a saved question as stored"
         (is (=? {:status "completed"}
                 (mt/user-http-request :rasta :post 202 (format "card/%d/query" (:id card))))))
       (testing "GET /api/dashboard/:id/params/:key/values lists the values of a field of orders"
         (is (seq (:values (mt/user-http-request :rasta :get 200
                                                 (format "dashboard/%d/params/total/values" (:id dashboard))))))))
     (testing "POST /api/dataset/parameter/remapping looks up the value of a field of orders"
       (is (= [5] (mt/user-http-request :rasta :post 200 "dataset/parameter/remapping"
                                        {:parameter {:id "quantity", :name "Quantity", :slug "quantity", :type "number/="}
                                         :field_ids [(mt/id :orders :quantity)]
                                         :value     5}))))
     (testing "GET /api/field/:id/search/:search-id lists the values of a field of orders"
       (is (seq (mt/user-http-request :rasta :get 200
                                      (format "field/%d/search/%d" (mt/id :orders :quantity) (mt/id :orders :quantity))
                                      :limit 3)))))))

(defn- a-day-ago []
  (t/minus (t/offset-date-time) (t/days 1)))

(defn- missing-filter-response
  "The 400 response of [[http-error]] that names `table-name` and Created At."
  [table-name]
  {:status 400
   :body   {:status "failed"
            :error  (format "Queries on %s need a filter on Created At." table-name)}})

(deftest edited-question-runs-test
  (testing "an unfiltered query on orders that names a pre-existing question on orders runs, pivots and downloads"
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (unfiltered-orders-query), :created_at (a-day-ago)}]
      (do-with-orders-rule!
       (fn []
         ;; no limit: a pivot with a limit fails the test-only check that its two ways of running agree
         (doseq [[endpoint body] (dataset-requests
                                  (mt/mbql-query orders {:aggregation [[:count]], :breakout [$user_id]}))]
           (testing (str "POST /api/" endpoint)
             (if (= endpoint "dataset/csv")
               (is (re-find #"Count" (mt/user-http-request :rasta :post 200 endpoint body :question-id card-id)))
               (is (=? {:status "completed"}
                       (mt/user-http-request :rasta :post 202 endpoint body :question-id card-id)))))))))))

(deftest query-on-pre-existing-question-runs-test
  (let [mp     (mt/metadata-provider)
        orders (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query orders, :created_at (a-day-ago)}]
      (let [requests (fn [query]
                       (dataset-requests
                        (-> query
                            (lib/aggregate (lib/count))
                            (lib/breakout (m/find-first #(= "USER_ID" (:name %)) (lib/breakoutable-columns query))))))
            on-card  (lib/query mp (lib.metadata/card mp card-id))]
        (do-with-orders-rule!
         (fn []
           (testing "an unfiltered query on a pre-existing unfiltered question on orders returns rows"
             (doseq [[endpoint body] (requests on-card)]
               (testing (str "POST /api/" endpoint)
                 (if (= endpoint "dataset/csv")
                   (is (< 1 (count (str/split-lines (mt/user-http-request :rasta :post 200 endpoint body)))))
                   (let [response (mt/user-http-request :rasta :post 202 endpoint body)]
                     (is (=? {:status "completed"} response))
                     (is (seq (mt/rows response))))))))
           (testing "the same query on orders gets the 400"
             (doseq [[endpoint body] (requests orders)]
               (testing (str "POST /api/" endpoint)
                 (is (=? (missing-filter-response "Orders")
                         (http-error :rasta endpoint body))))))))))))

(deftest edited-question-not-exempt-test
  (mt/with-temp [:model/Collection {coll-id :id}         {}
                 :model/Card       {card-id :id}         {:dataset_query (unfiltered-orders-query)
                                                          :created_at    (a-day-ago)}
                 :model/Card       {hidden-card-id :id}  {:dataset_query (unfiltered-orders-query)
                                                          :created_at    (a-day-ago)
                                                          :collection_id coll-id}]
    (mt/with-non-admin-groups-no-collection-perms coll-id
      (do-with-orders-rule!
       (fn []
         (mt/with-temp [:model/Card {new-card-id :id} {:dataset_query (unfiltered-orders-query)}]
           (doseq [[endpoint body] (dataset-requests (unfiltered-orders-query))]
             (testing (str "POST /api/" endpoint " naming a question the user cannot read gives the same 400")
               (is (=? (missing-filter-response "Orders")
                       (http-error :rasta endpoint body :question-id hidden-card-id)))))
           (doseq [[label question-id] [["a question that does not exist" Integer/MAX_VALUE]
                                        ["a question created after the rule" new-card-id]]]
             (testing (str "POST /api/dataset naming " label " gives the same 400")
               (is (=? (missing-filter-response "Orders")
                       (http-error :rasta "dataset" (unfiltered-orders-query) :question-id question-id))))))
         (testing "a query on another Table with a rule that names the question on orders gives that Table's 400"
           (mt/with-temp-vals-in-db :model/Table (mt/id :people) {:required_filter_field_id (mt/id :people :created_at)
                                                                  :required_filter_set_at   (t/offset-date-time)}
             (is (=? (missing-filter-response "People")
                     (http-error :rasta "dataset"
                                 (mt/mbql-query people {:aggregation [[:count]], :breakout [$source], :limit 1})
                                 :question-id card-id))))))))))

(deftest client-sent-exemption-test
  (testing "a query whose own :info names a pre-existing question gets the 400"
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (unfiltered-orders-query), :created_at (a-day-ago)}]
      (do-with-orders-rule!
       (fn []
         (let [query (assoc (unfiltered-orders-query) :info {:card-id card-id})]
           ;; the export endpoint rejects a query whose :info has keys
           (doseq [[endpoint body] [["dataset" query]
                                    ["dataset/pivot" (assoc query :pivot_rows [0] :pivot_cols [])]]]
             (testing (str "POST /api/" endpoint)
               (is (=? (missing-filter-response "Orders")
                       (http-error :rasta endpoint body)))))))))))

(defn- rejections
  "The value of the rejections counter for each source in `system`."
  [system]
  (into {}
        (map (fn [source]
               [source (mt/metric-value system :metabase-required-filter/rejections {:source source})]))
        ["query-run" "question-save" "table-data"]))

(defn- counts?
  "Whether `system`'s rejections counter has the counts of `expected`, and 0 for every other source."
  [system expected]
  (= (merge {"query-run" 0.0, "question-save" 0.0, "table-data" 0.0} (update-vals expected double))
     (rejections system)))

(deftest ^:synchronized rejections-counter-test
  (mt/with-prometheus-system! [_ system]
    (do-with-orders-rule!
     (fn []
       (testing "a query that has the required filter counts no rejection"
         (prometheus/clear! :metabase-required-filter/rejections)
         (mt/user-http-request :crowberto :post 202 "dataset"
                               (mt/mbql-query orders {:aggregation [[:count]]
                                                      :filter      [:time-interval $created_at -30 :day]}))
         (is (counts? system {})))
       (testing "POST /api/dataset with an unfiltered query counts one query-run rejection"
         (prometheus/clear! :metabase-required-filter/rejections)
         (http-error :crowberto "dataset" (unfiltered-orders-query))
         (is (counts? system {"query-run" 1})))
       (testing "POST /api/dataset/pivot with an unfiltered query counts one query-run rejection"
         ;; the parity check, on only in tests, runs every pivot flow, and each flow counts its own rejection
         (pivot.tu/without-pivot-parity-check
          (doseq [native? [false true]]
            (testing (str "with use-native-pivot-tables " native?)
              (mt/with-temporary-setting-values [use-native-pivot-tables native?]
                (prometheus/clear! :metabase-required-filter/rejections)
                (is (=? {:status 400}
                        (http-error :crowberto "dataset/pivot"
                                    (assoc (unfiltered-orders-query) :pivot_rows [0] :pivot_cols []))))
                (is (counts? system {"query-run" 1})))))))
       (testing "POST /api/card with an unfiltered query counts one question-save rejection and no query-run rejection"
         (prometheus/clear! :metabase-required-filter/rejections)
         (mt/user-http-request :crowberto :post 400 "card" {:name                   (mt/random-name)
                                                            :type                   "question"
                                                            :display                "table"
                                                            :visualization_settings {}
                                                            :dataset_query          (unfiltered-orders-query)})
         (is (counts? system {"question-save" 1})))
       (testing "GET /api/table/:id/data on a Table whose rule has no default value counts one table-data rejection"
         (prometheus/clear! :metabase-required-filter/rejections)
         (mt/user-http-request :crowberto :get 400 (format "table/%d/data" (mt/id :orders)))
         (is (counts? system {"table-data" 1})))))))
