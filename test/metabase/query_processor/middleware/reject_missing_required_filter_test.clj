(ns metabase.query-processor.middleware.reject-missing-required-filter-test
  {:clj-kondo/config '{:linters
                       ;; the tests of REST endpoints and of the rule stored in the app DB need app DB rows
                       {:discouraged-var {metabase.test/with-temp           {:level :off}
                                          toucan2.tools.with-temp/with-temp {:level :off}}
                        :deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.middleware.reject-missing-required-filter-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.analytics.prometheus :as prometheus]
   [metabase.driver.common.table-rows-sample :as table-rows-sample]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor :as qp]
   [metabase.query-processor.interface :as qp.i]
   [metabase.query-processor.middleware.permissions :as qp.perms]
   [metabase.query-processor.pivot.test-util :as pivot.tu]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.warehouse-schema.metadata-from-qp :as metadata-from-qp]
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

(defn- run [mp query]
  (mt/rows (qp/process-query (lib/query mp query))))

(defn- missing-filter-error [mp query]
  (try
    (qp/process-query (lib/query mp query))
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
                                                              "1900-01-01"))))}]
             :cards    [{:id            1
                         :name          "All orders"
                         :database-id   (mt/id)
                         :dataset-query (mt/mbql-query orders)}]})]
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
      (testing "a filter on created_at inside an OR satisfies the rule"
        (is (= 1 (count (run mp (mt/mbql-query orders {:filter [:or (created-at-filter) [:= $user_id 1]]
                                                       :limit  1}))))))
      (doseq [[label query]
              {"the only filter on created_at is inside a segment"
               (mt/mbql-query orders {:filter [:segment 1], :limit 1})

               "the only filter on created_at is in a second stage, after an aggregation"
               (mt/mbql-query orders {:source-query {:source-table $$orders
                                                     :aggregation  [[:count]]
                                                     :breakout     [!month.created_at]}
                                      :filter       [:>
                                                     [:field "CREATED_AT" {:base-type :type/DateTime}]
                                                     "1900-01-01"]})

               "the only filter is on created_at of a joined copy of orders"
               (mt/mbql-query orders {:joins  [{:source-table $$orders
                                                :alias        "o2"
                                                :condition    [:= $id &o2.orders.id]
                                                :fields       :none}]
                                      :filter [:> &o2.orders.created_at "1900-01-01"]
                                      :limit  1})

               "the query has no filter and a parameter that targets created_at"
               (assoc (mt/mbql-query orders {:limit 1})
                      :parameters [{:type   :date/all-options
                                    :value  "past30years"
                                    :target [:dimension [:field (mt/id :orders :created_at) nil]]}])}]
        (testing label
          (is (rejected? mp query))))
      (testing "joining orders in to a query on another Table runs"
        (is (= 1 (count (run mp (mt/mbql-query people {:joins [{:source-table $$orders
                                                                :alias        "o"
                                                                :condition    [:= $id &o.orders.user_id]
                                                                :fields       :none}]
                                                       :limit 1}))))))
      (testing "a query built on a saved question on orders runs"
        (is (= 1 (count (run mp {:database (mt/id)
                                 :type     :query
                                 :query    {:source-table "card__1", :limit 1}})))))
      (testing "a native query on orders runs"
        (is (= 1 (count (run mp (mt/native-query {:query "SELECT * FROM ORDERS LIMIT 1"})))))))))

(deftest ^:parallel no-rule-test
  (testing "a query on a Table with no rule runs"
    (mt/with-current-user (mt/user->id :crowberto)
      (is (= 1 (count (run (mt/metadata-provider) (mt/mbql-query orders {:limit 1}))))))))

(deftest ^:parallel no-rule-app-db-statement-test
  (testing "with no rule, the check runs no app DB statement"
    (mt/with-current-user (mt/user->id :rasta)
      (let [query       (mt/mbql-query orders {:limit 1})
            count-calls (fn []
                          (t2/with-call-count [call-count]
                            (qp/process-query query)
                            (call-count)))]
        (count-calls)
        (is (= (binding [qp.i/*skip-required-filter-check* true]
                 (count-calls))
               (count-calls)))))))

(deftest ^:parallel users-and-system-queries-test
  (let [mp    (orders-rule-provider)
        query (mt/mbql-query orders {:limit 1})]
    (testing "a non-admin is rejected"
      (mt/with-current-user (mt/user->id :rasta)
        (is (rejected? mp query))))
    (testing "a query with no user, such as sync, runs"
      (is (= 1 (count (run mp query)))))
    (mt/with-current-user (mt/user->id :crowberto)
      (testing "a query for dashboard filter values runs"
        (binding [qp.perms/*param-values-query* true]
          (is (= 1 (count (run mp query))))))
      (testing "a query that Metabase builds to read a Table's values runs"
        (binding [qp.i/*skip-required-filter-check* true]
          (is (= 1 (count (run mp query)))))))))

(deftest ^:parallel field-states-test
  (mt/with-current-user (mt/user->id :crowberto)
    (let [query (mt/mbql-query orders {:limit 1})]
      (testing "while the required field is inactive, the rule is off"
        (let [mp (orders-rule-provider {:fields [{:id (mt/id :orders :created_at), :active false}]})]
          (is (= 1 (count (run mp query))))))
      (testing "when the required field is active again, the rule is on"
        (let [mp (orders-rule-provider {:fields [{:id (mt/id :orders :created_at), :active true}]})]
          (is (rejected? mp query))))
      (testing "while the required field is sensitive, the rule is off"
        (let [mp (orders-rule-provider {:fields [{:id              (mt/id :orders :created_at)
                                                  :visibility-type :sensitive}]})]
          (is (= 1 (count (run mp query)))))))))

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

(deftest rule-in-app-db-test
  (do-with-orders-rule!
   (fn []
     (testing "an admin's unfiltered query is rejected"
       (mt/with-current-user (mt/user->id :crowberto)
         (is (thrown-with-msg? clojure.lang.ExceptionInfo missing-filter-message
                               (qp/process-query (mt/mbql-query orders {:limit 1}))))))
     (testing "a query that Metabase builds to read a Table's values runs with a user bound"
       (mt/with-current-user (mt/user->id :rasta)
         (is (= 1 (count (get-in (metadata-from-qp/table-query (mt/id :orders) #(lib/limit % 1))
                                 [:data :rows])))))))))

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
   ["dataset/pivot" (assoc query :pivot_rows [0] :pivot_cols [])  "ad-hoc"]
   ["dataset/csv"   {:query (json/encode query)}                  "csv-download"]])

(deftest dataset-endpoints-test
  (do-with-orders-rule!
   (fn []
     (let [query (unfiltered-orders-query)]
       (doseq [[endpoint body context] (dataset-requests query)]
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
             (testing (str "POST /api/" endpoint)
               (doseq [[label question-id] [["a question the user cannot read" hidden-card-id]
                                            ["a question that does not exist" Integer/MAX_VALUE]
                                            ["a question created after the rule" new-card-id]]]
                 (testing (str "naming " label " gives the same 400")
                   (is (=? (missing-filter-response "Orders")
                           (http-error :rasta endpoint body :question-id question-id))))))))
         (testing "a query on another Table with a rule that names the question on orders gives that Table's 400"
           (mt/with-temp-vals-in-db :model/Table (mt/id :people) {:required_filter_field_id (mt/id :people :created_at)
                                                                  :required_filter_set_at   (t/offset-date-time)}
             (let [query (mt/mbql-query people {:aggregation [[:count]], :breakout [$source], :limit 1})]
               (doseq [[endpoint body] (dataset-requests query)]
                 (testing (str "POST /api/" endpoint)
                   (is (=? (missing-filter-response "People")
                           (http-error :rasta endpoint body :question-id card-id)))))))))))))

(deftest agent-api-query-test
  (testing "the Agent API runs an unfiltered query on orders with the check"
    (mt/with-temporary-setting-values [deprecated-agent-api-enabled? true]
      (do-with-orders-rule!
       (fn []
         (let [handle (u/encode-base64 (json/encode (lib/prepare-for-serialization
                                                     (lib/query (mt/metadata-provider) (unfiltered-orders-query)))))]
           (is (=? (missing-filter-response "Orders")
                   (http-error :rasta "agent/v1/execute" {:query handle})))))))))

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
         (is (counts? system {"table-data" 1})))
       (testing "GET /api/table/:id/data that gets the default value counts no rejection"
         (prometheus/clear! :metabase-required-filter/rejections)
         (mt/with-temp-vals-in-db :model/Table (mt/id :orders) {:required_filter_default {:type "relative-date"
                                                                                          :value -30
                                                                                          :unit "day"}}
           (mt/user-http-request :crowberto :get 202 (format "table/%d/data" (mt/id :orders))))
         (is (counts? system {})))))))
