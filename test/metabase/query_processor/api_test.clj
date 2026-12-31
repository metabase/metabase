(ns metabase.query-processor.api-test
  "Unit tests for /api/dataset endpoints. There are additional tests for downloading XLSX/CSV/JSON results generally in
  [[metabase.query-processor.streaming-test]] and specifically for each format
  in [[metabase.query-processor.streaming.csv-test]] etc."
  {:clj-kondo/config '{:linters
                       ;; allowing `with-temp` here for now since this tests the REST API which doesn't fully use
                       ;; metadata providers.
                       {:discouraged-var {metabase.test/with-temp           {:level :off}
                                          toucan2.tools.with-temp/with-temp {:level :off}}
                        :deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.api-test]}}}}}}
  (:require
   [clojure.data.csv :as csv]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.api.test-util :as api.test-util]
   [metabase.collections.models.collection :as collection]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.equality :as lib.equality]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.util.unique-name-generator]
   [metabase.models.interface :as mi]
   [metabase.parameters.custom-values :as custom-values]
   [metabase.permissions.core :as perms]
   [metabase.query-processor.api :as api.dataset]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.middleware.constraints :as qp.constraints]
   [metabase.query-processor.pivot.test-util :as qp.pivot.test-util]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.query-processor.util :as qp.util]
   [metabase.test :as mt]
   [metabase.test.data.users :as test.users]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [metabase.users.models.user :as user]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- format-response [m]
  (when-not (map? m)
    (throw (ex-info (format "Expected results to be a map! Got: %s" (u/pprint-to-str m))
                    {:results m})))
  (into
   {}
   (for [[k v] (-> m
                   (m/dissoc-in [:data :results_metadata])
                   (m/dissoc-in [:data :insights]))]
     (cond
       (contains? #{:id :started_at :running_time :hash :cache_hash :auth_method :metabase_version} k)
       [k (boolean v)]

       (and (= :data k) (contains? v :native_form))
       [k (update v :native_form boolean)]

       :else
       [k v]))))

(defn- most-recent-query-execution-for-query [query]
  ;; it might take a fraction of a second for the QueryExecution to show up, it's saved asynchronously. So wait a bit
  ;; and retry if it's not there yet.
  (letfn [(thunk []
            (t2/select-one :model/QueryExecution
                           :hash (qp.util/query-hash query)
                           {:order-by [[:started_at :desc]]}))]
    (loop [retries 3]
      (or (thunk)
          (when (pos? retries)
            (Thread/sleep 100)
            (recur (dec retries)))))))

(deftest basic-query-test
  (testing "POST /api/dataset"
    (testing "\nJust a basic sanity check to make sure Query Processor endpoint is still working correctly."
      (mt/with-temporary-setting-values [synchronous-batch-updates true]
        (let [query (mt/mbql-query checkins
                      {:aggregation [[:count]]})
              result (mt/user-http-request :crowberto :post 202 "dataset" query)]
          (testing "\nAPI Response"
            (is (=?
                 {:data                   {:rows             [[1000]]
                                           :cols             [(mt/obj->json->obj (qp.test-util/aggregate-col :count))]
                                           :native_form      true
                                           :results_timezone "UTC"}
                  :row_count              1
                  :status                 "completed"
                  :context                "ad-hoc"
                  :json_query             {:lib/type   "mbql/query"
                                           :database   (mt/id)
                                           :stages     [{:lib/type     "mbql.stage/mbql"
                                                         :source-table (mt/id :checkins)
                                                         :aggregation  [["count" {:lib/uuid string?}]]}]
                                           :middleware {:add-default-userland-constraints? true
                                                        :js-int-to-string?                 true}}
                  :started_at             true
                  :running_time           true
                  :average_execution_time nil
                  :database_id            (mt/id)}
                 (format-response result))))
          (testing "\nSaved QueryExecution"
            (is (= {:hash             true
                    :row_count        1
                    :result_rows      1
                    :context          :ad-hoc
                    :executor_id      (mt/user->id :crowberto)
                    :native           false
                    :pulse_id         nil
                    :card_id          nil
                    :is_sandboxed     false
                    :sandbox_details  nil
                    :dashboard_id     nil
                    :transform_id     nil
                    :lens_id          nil
                    :lens_params      nil
                    :error            nil
                    :id               true
                    :action_id        nil
                    :cache_hit        false
                    :cache_hash       false
                    :parameterized    false
                    :database_id      (mt/id)
                    :started_at       true
                    :running_time     true
                    :embedding_client nil
                    :embedding_client_identifier nil
                    :embedding_hostname nil
                    :embedding_path nil
                    :embedding_route nil
                    :embedding_sdk_version nil
                    :metabase_version true
                    :auth_method      true
                    :ip_address       nil
                    :is_db_routed     false
                    :is_impersonated  false
                    :parameters       nil
                    :tenant_id        nil
                    :user_agent       nil
                    :sanitized_user_agent nil
                    :metabot_conversation_id nil
                    :metabot_message_id nil
                    :metabot_tool_call_id nil
                    :metabot_rerun    nil}
                   (format-response (most-recent-query-execution-for-query query))))))))))

(deftest failure-test
  ;; clear out recent query executions!
  (t2/delete! :model/QueryExecution)
  (testing "POST /api/dataset"
    (testing "\nA failed query should return a 400 response from the API"
      ;; QueryExecutions are saved in async batches by default; save them synchronously so we can assert on them
      (mt/with-temporary-setting-values [synchronous-batch-updates true]
        ;; Error message's format can differ a bit depending on DB version and the comment we prepend to it, so check
        ;; that it exists and contains the substring "Syntax error in SQL statement"
        (let [query  {:database (mt/id)
                      :type     "native"
                      :native   {:query "foobar"}}
              result (mt/user-http-request :crowberto :post 400 "dataset" query)]
          (testing "\nAPI Response"
            (is (malli= [:map
                         [:data        [:map
                                        [:rows [:= []]]
                                        [:cols [:= []]]]]
                         [:row_count   [:= 0]]
                         [:status      [:= "failed"]]
                         [:context     [:= "ad-hoc"]]
                         [:error       #"Syntax error in SQL statement"]
                         [:json_query  [:map
                                        [:database   [:= (mt/id)]]
                                        [:lib/type   [:= "mbql/query"]]
                                        [:stages     [:sequential [:map
                                                                   [:lib/type [:= "mbql.stage/native"]]
                                                                   [:native   [:= "foobar"]]]]]
                                        [:middleware [:map
                                                      [:add-default-userland-constraints? [:= true]]
                                                      [:js-int-to-string?                 [:= true]]]]]]
                         [:database_id [:= (mt/id)]]
                         [:state       [:= "42000"]]
                         [:class       [:= "class org.h2.jdbc.JdbcSQLSyntaxErrorException"]]]
                        result)))
          (testing "\nSaved QueryExecution"
            (is (malli=
                 [:map
                  [:hash         (ms/InstanceOfClass (Class/forName "[B"))]
                  [:id           ms/PositiveInt]
                  [:result_rows  [:= 0]]
                  [:row_count    [:= 0]]
                  [:context      [:= :ad-hoc]]
                  [:error        #"Syntax error in SQL statement"]
                  [:database_id  [:= (mt/id)]]
                  [:executor_id  [:= (mt/user->id :crowberto)]]
                  [:native       [:= true]]
                  [:pulse_id     nil?]
                  [:card_id      nil?]
                  [:dashboard_id nil?]]
                 (most-recent-query-execution-for-query query)))))))))

(defn- test-download-response-headers
  [url]
  (-> (client/client-full-response (test.users/username->token :rasta)
                                   :post 200 url
                                   {:query (mt/mbql-query checkins {:limit 1})})
      :headers
      (select-keys ["Cache-Control" "Content-Disposition" "Content-Type" "Expires" "X-Accel-Buffering"])
      (update "Content-Disposition" #(some-> % (str/replace #"query_result_.+(\.\w+)"
                                                            "query_result_<timestamp>$1")))))

(deftest download-response-headers-test
  (testing "Make sure CSV/etc. download requests come back with the correct headers"
    (is (= {"Cache-Control"       "max-age=0, no-cache, must-revalidate, proxy-revalidate"
            "Content-Disposition" "attachment; filename=\"query_result_<timestamp>.csv\""
            "Content-Type"        "text/csv"
            "Expires"             "Tue, 03 Jul 2001 06:00:00 GMT"
            "X-Accel-Buffering"   "no"}
           (test-download-response-headers "dataset/csv")))
    (is (= {"Cache-Control"       "max-age=0, no-cache, must-revalidate, proxy-revalidate"
            "Content-Disposition" "attachment; filename=\"query_result_<timestamp>.json\""
            "Content-Type"        "application/json; charset=utf-8"
            "Expires"             "Tue, 03 Jul 2001 06:00:00 GMT"
            "X-Accel-Buffering"   "no"}
           (test-download-response-headers "dataset/json")))
    (is (= {"Cache-Control"       "max-age=0, no-cache, must-revalidate, proxy-revalidate"
            "Content-Disposition" "attachment; filename=\"query_result_<timestamp>.xlsx\""
            "Content-Type"        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "Expires"             "Tue, 03 Jul 2001 06:00:00 GMT"
            "X-Accel-Buffering"   "no"}
           (test-download-response-headers "dataset/xlsx")))))

(deftest check-that-we-can-export-the-results-of-a-nested-query
  (mt/with-temp-copy-of-db
    (mt/with-temp [:model/Card card {:dataset_query {:database (mt/id)
                                                     :type     :native
                                                     :native   {:query "SELECT * FROM USERS;"}}}]
      (letfn [(do-test []
                (let [result (mt/user-http-request :rasta :post 200 "dataset/csv"
                                                   {:query {:database lib.schema.id/saved-questions-virtual-database-id
                                                            :type     :query
                                                            :query    {:source-table (str "card__" (u/the-id card))}}})]
                  (is (some? result))
                  (when (some? result)
                    (is (= 16
                           (count (csv/read-csv result)))))))]
        (mt/with-no-data-perms-for-all-users!
          (testing "with data perms"
            (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/download-results :one-million-rows)
            (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
            (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :query-builder)
            (do-test))
          (testing "with collection perms only"
            (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/download-results :one-million-rows)
            (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
            (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :no)
            (do-test)))))))

(deftest native-query-with-long-column-alias
  (testing "nested native query with long column alias (#47584)"
    (let [short-col-name       "coun"
          long-col-name        "Total_number_of_people_from_each_state_separated_by_state_and_then_we_do_a_count"
          ;; Lightly validate the native form that comes back. Resist the urge to check for exact equality.
          validate-native-form (fn [native-form-lines]
                                 (and (some #(str/includes? % short-col-name) native-form-lines)
                                      (some #(str/includes? % long-col-name) native-form-lines)))
          ;; Disable truncate-alias when compiling the native query to ensure we don't truncate the column.
          ;; We want to simulate a user-defined query where the column name is long, but valid for the driver.
          native-sub-query     (mt/with-dynamic-fn-redefs [metabase.lib.util.unique-name-generator/truncate-alias
                                                           (fn mock-truncate-alias
                                                             [ss & _] ss)]
                                 ;; make sure the schema checks don't fail for aliases > 60 characters
                                 (mu/disable-enforcement
                                   (-> (mt/mbql-query people
                                         {:source-table $$people
                                          :aggregation  [[:aggregation-options [:count] {:name short-col-name}]]
                                          :breakout     [[:field %state {:name long-col-name}]]
                                          :limit        5})
                                       qp.compile/compile
                                       :query)))
          _                    (is (not (str/includes? native-sub-query "_00028d48"))
                                   "double-check that the native-sub-query was not truncated")
          native-query         (mt/native-query {:query native-sub-query})
          ;; Let metadata-provider-with-cards-with-metadata-for-queries calculate the result-metadata.
          metadata-provider    (qp.test-util/metadata-provider-with-cards-with-metadata-for-queries [native-query])
          metadata-card        (lib.metadata/card metadata-provider 1)]
      (mt/with-temp
        [:model/Card card {:dataset_query   native-query
                           :entity_id       (:entity-id metadata-card)
                           :result_metadata (:result-metadata metadata-card)}]
        (let [card-query {:database (mt/id)
                          :type     "query"
                          :query    {:source-table (str "card__" (u/the-id card))}}]
          (mt/with-native-query-testing-context card-query
            (testing "POST /api/dataset/native"
              (is (=? {:query  validate-native-form
                       :params nil}
                      (-> (mt/user-http-request :crowberto :post 200 "dataset/native" card-query)
                          (update :query #(str/split-lines (or (driver/prettify-native-form :h2 %)
                                                               "error: no query generated")))))))
            (testing "POST /api/dataset"
              (is (=?
                   {:data        {:rows             [["AK" 68] ["AL" 56] ["AR" 49] ["AZ" 20] ["CA" 90]]
                                  :cols             [{:name         long-col-name
                                                      :display_name long-col-name
                                                      :field_ref    ["field" long-col-name {}]
                                                      :source       "fields"}
                                                     {:name         short-col-name
                                                      :display_name short-col-name
                                                      :field_ref    ["field" short-col-name {}]
                                                      :source       "fields"}]
                                  :native_form      {:query  validate-native-form
                                                     :params nil}
                                  :results_timezone "UTC"}
                    :row_count   5
                    :status      "completed"
                    :context     "ad-hoc"
                    :json_query  {:lib/type   "mbql/query"
                                  :database   (mt/id)
                                  :stages     [{:lib/type    "mbql.stage/mbql"
                                                :source-card (u/the-id card)}]
                                  :middleware {:add-default-userland-constraints? true
                                               :js-int-to-string?                 true}}
                    :database_id (mt/id)}
                   (-> (mt/user-http-request :crowberto :post 202 "dataset" card-query)
                       (update-in [:data :native_form :query]
                                  #(str/split-lines (or (driver/prettify-native-form :h2 %)
                                                        "error: no query generated")))))))))))))

(deftest native-checks-source-card-read-permission-test
  (testing "POST /api/dataset/native requires read permission on a referenced source Card"
    (mt/with-temp [:model/Collection coll {}
                   :model/Card       card {:collection_id (:id coll)
                                           :database_id   (mt/id)
                                           :dataset_query (mt/native-query {:query "SELECT 1 AS n"})}]
      (perms/revoke-collection-permissions! (perms/all-users-group) coll)
      (mt/with-no-data-perms-for-all-users!
        (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
        (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :query-builder-and-native)
        (is (false? (mt/with-test-user :rasta (mi/can-read? (t2/hydrate card :can_read)))))
        (testing "source-table card__N"
          (is (mt/user-http-request :rasta :post 403 "dataset/native"
                                    {:database (mt/id)
                                     :type     "query"
                                     :query    {:source-table (str "card__" (:id card))}})))
        (testing "card template tag"
          (is (mt/user-http-request :rasta :post 403 "dataset/native"
                                    {:database (mt/id)
                                     :type     "native"
                                     :native   {:query "SELECT * FROM {{#c}}"
                                                :template-tags {"#c" {:id "x" :name "#c" :display-name "c"
                                                                      :type "card" :card-id (:id card)}}}})))))))

(deftest native-compiles-readable-source-card-test
  (testing "POST /api/dataset/native returns the compiled query when the user can read the source Card"
    (mt/with-temp [:model/Card card {:database_id   (mt/id)
                                     :dataset_query (mt/native-query {:query "SELECT 1 AS n"})}]
      (is (=? {:query some?}
              (mt/user-http-request :crowberto :post 200 "dataset/native"
                                    {:database (mt/id)
                                     :type     "query"
                                     :query    {:source-table (str "card__" (:id card))}}))))))

(deftest formatted-results-ignore-query-constraints
  (testing "POST /api/dataset/:format"
    (testing "Downloading CSV/JSON/XLSX results shouldn't be subject to the default query constraints (#9831)"
      ;; even if the query comes in with `add-default-userland-constraints` (as will be the case if the query gets saved
      (mt/with-dynamic-fn-redefs [qp.constraints/default-query-constraints (constantly {:max-results 10, :max-results-bare-rows 10})]
        (doseq [:let     [query {:database (mt/id)
                                 :type     :query
                                 :query    {:source-table (mt/id :venues)}
                                 :middleware
                                 {:add-default-userland-constraints? true
                                  :userland-query?                   true}}]
                encoded? [true false]
                :let     [query (cond-> query
                                  encoded? json/encode)]]
          (let [result (mt/user-http-request :crowberto :post 200 "dataset/csv"
                                             {:query query})]
            (is (some? result))
            (when (some? result)
              (is (= 101
                     (count (csv/read-csv result)))))))))))

(deftest ^:parallel export-with-remapped-fields
  (testing "POST /api/dataset/:format"
    (testing "Downloaded CSV/JSON/XLSX results should respect remapped fields (#18440)"
      (let [query {:database (mt/id)
                   :type     :query
                   :query    {:source-table (mt/id :venues)
                              :limit 1}
                   :middleware
                   {:add-default-userland-constraints? true
                    :userland-query?                   true}}]
        (doseq [encoded? [true false]
                :let     [query (cond-> query
                                  encoded? json/encode)]]
          (testing (format "encoded? %b" encoded?)
            (doseq [mp [(lib.tu/remap-metadata-provider
                         (mt/metadata-provider)
                         (mt/id :venues :category_id)
                         (mt/id :categories :name))
                        (lib.tu/remap-metadata-provider
                         (mt/metadata-provider)
                         (mt/id :venues :category_id)
                         (mapv first (mt/rows (qp/process-query
                                               (mt/mbql-query categories
                                                 {:fields [$name], :order-by [[:asc $id]]})))))]]
              (qp.store/with-metadata-provider mp
                (let [result (mt/user-http-request :crowberto :post 200 "dataset/csv"
                                                   {:query query})]
                  (is (str/includes? result "Asian")))))))))))

(deftest non-download-queries-should-still-get-the-default-constraints
  (testing (str "non-\"download\" queries should still get the default constraints "
                "(this also is a sanitiy check to make sure the `with-redefs` in the test above actually works)")
    (mt/with-dynamic-fn-redefs [qp.constraints/default-query-constraints (constantly {:max-results 10, :max-results-bare-rows 10})]
      (let [{row-count :row_count, :as result}
            (mt/user-http-request :crowberto :post 202 "dataset"
                                  {:database (mt/id)
                                   :type     :query
                                   :query    {:source-table (mt/id :venues)}})]
        (is (= 10
               (or row-count result)))))))

(deftest check-permissions-test
  (testing "make sure `POST /dataset` calls check user permissions"
    (mt/with-temp-copy-of-db
      ;; give all-users *partial* permissions for the DB, so we know we're checking more than just read permissions for
      ;; the Database
      (mt/with-no-data-perms-for-all-users!
        (perms/set-table-permission! (perms/all-users-group) (mt/id :categories) :perms/create-queries :query-builder)
        (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
        (is (malli= [:map
                     [:status [:= "failed"]]
                     [:error  [:= "You do not have permissions to run this query."]]]
                    (mt/user-http-request :rasta :post "dataset"
                                          (mt/mbql-query venues {:limit 1}))))))))

(deftest blocked-database-permissions-test
  (testing "POST /api/dataset should return an error when the user has blocked view-data permissions on the database (OSS)"
    (mt/with-premium-features #{}
      (mt/with-temp-copy-of-db
        (mt/with-no-data-perms-for-all-users!
          (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :blocked)
          (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :no)
          (is (malli= [:map
                       [:status [:= "failed"]]
                       [:error  [:= "You do not have permissions to run this query."]]]
                      (mt/user-http-request :rasta :post "dataset"
                                            (mt/mbql-query venues {:limit 1})))))))))

(defn- count-by-price-query
  "A count of rows by price, on the venues table or on the Card with `card-id`."
  ([]
   (let [mp (mt/metadata-provider)]
     (count-by-price-query mp (lib.metadata/table mp (mt/id :venues)))))
  ([card-id]
   (let [mp (mt/metadata-provider)]
     (count-by-price-query mp (lib.metadata/card mp card-id))))
  ([mp source]
   (let [query (lib/query mp source)
         price (m/find-first #(= "PRICE" (:name %)) (lib/breakoutable-columns query))]
     (-> query
         (lib/aggregate (lib/count))
         (lib/breakout price)
         (dissoc :lib/metadata)))))

(defn- venues-model []
  (let [mp (mt/metadata-provider)]
    (mt/card-with-metadata {:type          :model
                            :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))})))

(defn- query-execution [query context]
  (t2/select-one :model/QueryExecution
                 :hash    (qp.util/query-hash query)
                 :context context
                 {:order-by [[:started_at :desc]]}))

(defn- result-data [response]
  {:status    (:status response)
   :row_count (:row_count response)
   :rows      (get-in response [:data :rows])
   :cols      (get-in response [:data :cols])})

(deftest stats-query-test
  (mt/with-temporary-setting-values [synchronous-batch-updates true]
    (let [query    (count-by-price-query)
          expected (mt/user-http-request :rasta :post 202 "dataset" query)
          stats    (mt/user-http-request :rasta :post 202 "dataset/stats" query)]
      (testing "POST /api/dataset/stats returns the same result as POST /api/dataset"
        (is (= [[1 22] [2 59] [3 13] [4 6]]
               (get-in stats [:data :rows])))
        (is (= (result-data expected)
               (result-data stats))))
      (testing "POST /api/dataset/stats records the run with the filter-stats context"
        (is (= "filter-stats" (:context stats)))
        (is (=? {:executor_id (mt/user->id :rasta)
                 :card_id     nil
                 :error       nil}
                (query-execution query :filter-stats)))))))

(deftest stats-query-prometheus-test
  (testing "POST /api/dataset/stats is counted apart from the other queries"
    (mt/with-prometheus-system! [_ system]
      (let [query       (count-by-price-query)
            bad-query   (dissoc (lib/native-query (mt/metadata-provider) "bad query") :lib/metadata)
            query-count (fn [status is-stats]
                          (mt/metric-value system :metabase-query-processor/query
                                           {:driver :h2 :status status :is-stats is-stats}))]
        (mt/user-http-request :crowberto :post 202 "dataset" query)
        (mt/user-http-request :crowberto :post 202 "dataset/stats" query)
        (mt/user-http-request :crowberto :post 202 "dataset/stats" query)
        (mt/user-http-request :crowberto :post 400 "dataset/stats" bad-query)
        (is (= 1.0 (query-count "success" false)))
        (is (= 2.0 (query-count "success" true)))
        (is (= 1.0 (query-count "failure" true)))))))

(deftest stats-query-permissions-test
  (doseq [route ["dataset" "dataset/stats"]]
    (testing (str "POST /api/" route " checks the data permissions")
      (testing "with permissions for another table only"
        (mt/with-temp-copy-of-db
          (mt/with-no-data-perms-for-all-users!
            (perms/set-table-permission! (perms/all-users-group) (mt/id :categories)
                                         :perms/create-queries :query-builder)
            (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
            (is (malli= [:map
                         [:status [:= "failed"]]
                         [:error  [:= "You do not have permissions to run this query."]]]
                        (mt/user-http-request :rasta :post route (count-by-price-query)))))))
      (testing "with blocked view-data permissions (OSS)"
        (mt/with-premium-features #{}
          (mt/with-temp-copy-of-db
            (mt/with-no-data-perms-for-all-users!
              (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :blocked)
              (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :no)
              (is (malli= [:map
                           [:status [:= "failed"]]
                           [:error  [:= "You do not have permissions to run this query."]]]
                          (mt/user-http-request :rasta :post route (count-by-price-query)))))))))
    (testing (str "POST /api/" route " checks the read permission on a source model")
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {collection-id :id} {}
                       :model/Card       {card-id :id}       (assoc (venues-model) :collection_id collection-id)]
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403 route (count-by-price-query card-id)))))))))

(deftest stats-query-on-table-adds-no-view-test
  (mt/with-temporary-setting-values [synchronous-batch-updates true]
    (mt/with-model-cleanup [:model/RecentViews :model/ViewLog]
      (mt/with-temp-vals-in-db :model/Table (mt/id :venues) {:view_count 0}
        (let [query      (count-by-price-query)
              user-id    (mt/user->id :crowberto)
              view-count #(t2/select-one-fn :view_count :model/Table :id (mt/id :venues))
              recent?    #(t2/exists? :model/RecentViews :user_id user-id :model "table" :model_id (mt/id :venues))]
          (t2/delete! :model/RecentViews :user_id user-id)
          (testing "POST /api/dataset/stats on a table adds no table view and no recent item"
            (mt/user-http-request :crowberto :post 202 "dataset/stats" query)
            (is (= 0 (view-count)))
            (is (not (recent?))))
          (testing "POST /api/dataset adds both for the same query"
            (mt/user-http-request :crowberto :post 202 "dataset" query)
            (is (= 1 (view-count)))
            (is (recent?))))))))

(deftest stats-query-on-model-is-not-a-card-run-test
  (mt/with-temporary-setting-values [synchronous-batch-updates true]
    (mt/with-model-cleanup [:model/RecentViews :model/ViewLog]
      (mt/with-temp [:model/Card {card-id :id} (venues-model)]
        (let [query      (count-by-price-query card-id)
              user-id    (mt/user->id :crowberto)
              view-count #(t2/select-one-fn :view_count :model/Card :id card-id)
              recent?    #(t2/exists? :model/RecentViews :user_id user-id :model "card" :model_id card-id)]
          (testing "POST /api/dataset/stats on a model records no card, and adds no card view and no recent item"
            (mt/user-http-request :crowberto :post 202 "dataset/stats" query)
            (is (=? {:card_id nil} (query-execution query :filter-stats)))
            (is (= 0 (view-count)))
            (is (not (recent?))))
          (testing "POST /api/dataset records the card, and adds both for the same query"
            (mt/user-http-request :crowberto :post 202 "dataset" query)
            (is (=? {:card_id card-id} (query-execution query :ad-hoc)))
            (is (= 1 (view-count)))
            (is (recent?))))))))

(deftest stats-query-on-model-keeps-model-metadata-test
  (testing "POST /api/dataset/stats returns the column display names from the metadata of a model"
    (let [model (update (venues-model) :result_metadata
                        (partial mapv #(cond-> % (= "PRICE" (:name %)) (assoc :display_name "Bird price"))))]
      (mt/with-temp [:model/Card {card-id :id} model]
        (let [query         (count-by-price-query card-id)
              display-names (fn [route]
                              (->> (mt/user-http-request :crowberto :post 202 route query)
                                   :data :cols (map :display_name)))]
          (is (= ["Bird price" "Count"]
                 (display-names "dataset/stats")))
          (is (= (display-names "dataset")
                 (display-names "dataset/stats"))))))))

(defn- orders-model
  "A model on the orders table whose `CREATED_AT` column has edited metadata."
  [query]
  {:type            :model
   :dataset_query   query
   :result_metadata (let [mp (mt/metadata-provider)]
                      (mapv #(cond-> % (= "CREATED_AT" (:name %)) (assoc :display_name    "Ordered on"
                                                                         :description     "Order date"
                                                                         :visibility_type :details-only))
                            (:result_metadata (mt/card-with-source-metadata-for-query
                                               (lib/query mp (lib.metadata/table mp (mt/id :orders)))))))})

(deftest model-metadata-only-applies-to-model-columns-test
  (testing "POST /api/dataset on a model does not apply its metadata to a joined column with the same name"
    (let [mp (mt/metadata-provider)]
      (doseq [[model-type model-query] {"MBQL"   (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                        "native" (lib/native-query mp (str "SELECT ID, USER_ID, PRODUCT_ID, SUBTOTAL, TAX,"
                                                                           " TOTAL, DISCOUNT, CREATED_AT, QUANTITY FROM ORDERS"))}]
        (testing (str model-type " model")
          (mt/with-temp [:model/Card {model-id :id} (orders-model model-query)]
            (let [mp      (mt/metadata-provider)
                  query   (lib/query mp (lib.metadata/card mp model-id))
                  query   (lib/join query (lib/join-clause (lib.metadata/table mp (mt/id :products))
                                                           [(lib/= (m/find-first #(= "PRODUCT_ID" (:name %)) (lib/visible-columns query))
                                                                   (lib.metadata/field mp (mt/id :products :id)))]))
                  created (fn [field-id]
                            (for [add-stage [identity lib/append-stage]
                                  :let      [column   (m/find-first #(= field-id (:id %)) (lib/breakoutable-columns query))
                                             response (mt/user-http-request :crowberto :post 202 "dataset"
                                                                            (-> query
                                                                                (lib/breakout (lib/with-temporal-bucket column :month))
                                                                                add-stage
                                                                                (dissoc :lib/metadata)))]
                                  columns   [(get-in response [:data :cols])
                                             (get-in response [:data :results_metadata :columns])]]
                              (select-keys (first columns) [:id :display_name :description :visibility_type])))]
              (testing "column of the model"
                (doseq [column (created (mt/id :orders :created_at))]
                  (is (= {:id              (mt/id :orders :created_at)
                          :display_name    "Ordered on: Month"
                          :description     "Order date"
                          ;; the model has `:details-only`, but the groups of a summary are always visible
                          :visibility_type "normal"}
                         column))))
              (testing "joined column"
                (doseq [column (created (mt/id :products :created_at))]
                  (is (=? {:id              (mt/id :products :created_at)
                           :display_name    "Products → Created At: Month"
                           :description     (symbol "nil #_\"key is not present.\"")
                           :visibility_type "normal"}
                          column)))))))))))

(deftest edited-model-properties-test
  (testing "POST /api/dataset on a model returns every property that people can edit in the columns of the model"
    (let [edits {:display_name       "Amount"
                 :description        "How many"
                 :semantic_type      "type/FK"
                 :fk_target_field_id (mt/id :people :id)
                 :settings           {:show_mini_bar true}
                 :visibility_type    "details-only"}]
      (is (= (set (map u/->snake_case_en (lib/model-preserved-keys false)))
             (set (keys edits))))
      (mt/with-temp [:model/Card {model-id :id} (update (orders-model (let [mp (mt/metadata-provider)]
                                                                        (lib/query mp (lib.metadata/table mp (mt/id :orders)))))
                                                        :result_metadata
                                                        (partial mapv #(cond-> % (= "QUANTITY" (:name %)) (merge edits))))]
        (let [mp    (mt/metadata-provider)
              query (lib/query mp (lib.metadata/card mp model-id))]
          (doseq [query [query (lib/append-stage query)]]
            (is (=? edits
                    (m/find-first #(= "QUANTITY" (:name %))
                                  (get-in (mt/user-http-request :crowberto :post 202 "dataset" (dissoc query :lib/metadata))
                                          [:data :cols]))))))))))

(deftest custom-column-of-model-that-copies-field-test
  (testing "POST /api/dataset on a model keeps a custom column that only copies a field apart from that field"
    (let [mp       (mt/metadata-provider)
          orders   (lib/query mp (lib.metadata/table mp (mt/id :orders)))
          subtotal (lib.metadata/field mp (mt/id :orders :subtotal))
          fields   (fn [query field-ids]
                     (lib/with-fields query (concat (for [id field-ids] (lib.metadata/field mp id))
                                                    [(lib/expression-ref query "Net")])))
          query    (lib/expression orders "Net" subtotal)]
      (doseq [query [(fields query [(mt/id :orders :id) (mt/id :orders :subtotal)])
                     (fields query [(mt/id :orders :id)])]
              edits [{} {:display_name "Net amount", :description "Without tax"}]]
        (mt/with-temp [:model/Card {model-id :id} (-> (mt/card-with-source-metadata-for-query query)
                                                      (assoc :type :model)
                                                      (update :result_metadata
                                                              (partial mapv #(cond-> % (= "Net" (:name %)) (merge edits)))))]
          (let [mp    (mt/metadata-provider)
                query (lib/query mp (lib.metadata/card mp model-id))]
            (doseq [query [query (lib/append-stage query)]]
              (is (= [(:display_name edits "Net") (:description edits)]
                     (->> (get-in (mt/user-http-request :crowberto :post 202 "dataset" (dissoc query :lib/metadata))
                                  [:data :cols])
                          (m/find-first #(= "Net" (:name %)))
                          ((juxt :display_name :description))))))))))))

(deftest parameter-on-results-test
  (testing "POST /api/dataset applies a parameter that targets the stage after the last one to the results of the query"
    (let [mp     (mt/metadata-provider)
          venues (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
      (mt/with-temp [:model/Card {model-id :id}    (assoc (mt/card-with-source-metadata-for-query venues) :type :model)
                     :model/Card {question-id :id} (mt/card-with-source-metadata-for-query venues)]
        (doseq [source [(lib.metadata/table mp (mt/id :venues))
                        (lib.metadata/card mp question-id)
                        (lib.metadata/card mp model-id)]
                :let   [query (lib/query mp source)
                        price (m/find-first #(= "PRICE" (:name %)) (lib/breakoutable-columns query))
                        query (-> query (lib/breakout price) (lib/aggregate (lib/count)))]]
          (testing (:lib/type source)
            (is (= [[1 22] [2 59]]
                   (mt/formatted-rows
                    [int int]
                    (mt/user-http-request :crowberto :post 202 "dataset"
                                          (-> (dissoc query :lib/metadata)
                                              (assoc :parameters [{:type   :number/>=
                                                                   :target [:dimension
                                                                            [:field "count" {:base-type :type/Integer}]
                                                                            {:stage-number 1}]
                                                                   :value  [20]}]))))))))))))

(deftest filter-on-date-plus-hours-of-question-on-model-test
  (testing "POST /api/dataset finds the rows of a day in a column of a question on a model that adds hours to a date"
    (let [mp     (mt/metadata-provider)
          people (lib/query mp (lib.metadata/table mp (mt/id :people)))]
      (mt/with-temp [:model/Card {model-id :id} (assoc (mt/card-with-source-metadata-for-query people) :type :model)]
        (let [mp       (mt/metadata-provider)
              model    (lib/query mp (lib.metadata/card mp model-id))
              question (lib/expression model "Later" (lib/datetime-add
                                                      (m/find-first #(= "BIRTH_DATE" (:name %)) (lib/visible-columns model))
                                                      9 :hour))]
          (mt/with-temp [:model/Card {question-id :id} {:dataset_query   question
                                                        :result_metadata (get-in (qp/process-query question)
                                                                                 [:data :results_metadata :columns])}]
            (let [mp    (mt/metadata-provider)
                  query (lib/query mp (lib.metadata/card mp question-id))
                  later (m/find-first #(= "Later" (:name %)) (lib/filterable-columns query))
                  query (-> query
                            (lib/filter (lib/= later "1986-12-12"))
                            (lib/aggregate (lib/count)))]
              (is (= [[1]]
                     (mt/rows (mt/user-http-request :crowberto :post 202 "dataset" (dissoc query :lib/metadata))))))))))))

(deftest old-model-with-two-joins-of-one-table-test
  (testing "POST /api/dataset on a model with metadata of an old version keeps the edits of two columns of one field"
    (let [mp         (mt/metadata-provider)
          product-id (lib.metadata/field mp (mt/id :orders :product_id))
          title      (lib.metadata/field mp (mt/id :products :title))
          join       (fn [query join-alias]
                       (lib/join query (-> (lib/join-clause (lib.metadata/table mp (mt/id :products))
                                                            [(lib/= product-id (lib.metadata/field mp (mt/id :products :id)))])
                                           (lib/with-join-alias join-alias)
                                           (lib/with-join-fields [title]))))
          query      (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                         (lib/with-fields [product-id])
                         (join "Bought")
                         (join "Gift"))
          titles     {"TITLE" "Bought title", "TITLE_2" "Gift title"}
          old-col    (fn [col]
                       (-> (m/remove-keys #(= (namespace %) "lib") col)
                           (m/assoc-some :display_name (titles (:name col)))))]
      (mt/with-temp [:model/Card {model-id :id} (-> (mt/card-with-source-metadata-for-query query)
                                                    (assoc :type :model)
                                                    (update :result_metadata (partial mapv old-col)))]
        (let [mp    (mt/metadata-provider)
              query (lib/query mp (lib.metadata/card mp model-id))]
          (doseq [query [query (lib/append-stage query)]]
            (is (= ["Product ID" "Bought title" "Gift title"]
                   (map :display_name (get-in (mt/user-http-request :crowberto :post 202 "dataset" (dissoc query :lib/metadata))
                                              [:data :cols]))))))))))

(deftest old-refs-to-renamed-joined-column-of-model-test
  (testing "POST /api/dataset on a model gives a joined column the name that the model gives it, however the query refers to it"
    (let [mp         (mt/metadata-provider)
          orders     (lib/query mp (lib.metadata/table mp (mt/id :orders)))
          product-id (lib.metadata/field mp (mt/id :orders :product_id))
          category   (lib.metadata/field mp (mt/id :products :category))
          joined     (lib/join orders (-> (lib/join-clause (lib.metadata/table mp (mt/id :products))
                                                           [(lib/= product-id (lib.metadata/field mp (mt/id :products :id)))])
                                          (lib/with-join-alias "Products")
                                          (lib/with-join-fields :all)))
          implicit   (lib/with-fields orders [product-id
                                              (m/find-first #(= (:id %) (:id category)) (lib/visible-columns orders))])]
      (doseq [[query options column-name] [[joined {:join-alias "Products"} "Products__CATEGORY"]
                                           [implicit {:source-field (:id product-id)} "PRODUCTS__via__PRODUCT_ID__CATEGORY"]]]
        (mt/with-temp [:model/Card {model-id :id} (-> (mt/card-with-source-metadata-for-query query)
                                                      (assoc :type :model)
                                                      (update :result_metadata
                                                              (partial mapv #(cond-> %
                                                                               (= (:id %) (:id category))
                                                                               (assoc :display_name "Kind", :description "Of product")))))]
          (doseq [field-ref [[:field (:id category) options]
                             [:field column-name {:base-type :type/Text}]]]
            (testing field-ref
              (is (=? [{:display_name "Kind", :description "Of product"} {:display_name "Count"}]
                      (get-in (mt/user-http-request :crowberto :post 202 "dataset"
                                                    ;; Lib does not make these refs anymore, but saved queries have them
                                                    {:database (mt/id)
                                                     :type     :query
                                                     :query    {:source-table (str "card__" model-id)
                                                                :aggregation  [[:count]]
                                                                :breakout     [field-ref]}})
                              [:data :cols]))))))))))

(deftest api-card-join-permissions-test
  (testing "POST /api/dataset should error for card join permission violations"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp-copy-of-db
        (mt/with-no-data-perms-for-all-users!
          (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
          (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :query-builder)
          (mt/with-temp [:model/Collection {accessible-collection-id :id} {}
                         :model/Collection {restricted-collection-id :id} {}]
            ;; Grant read permissions only to the accessible collection
            (perms/grant-collection-read-permissions! (perms/all-users-group) accessible-collection-id)
            (mt/with-temp [:model/Card {venues-card-id :id} {:collection_id accessible-collection-id
                                                             :dataset_query (mt/mbql-query venues
                                                                              {:fields [$id $name $category_id]
                                                                               :order-by [[:asc $id]]
                                                                               :limit 5})}
                           :model/Card {categories-card-id :id} {:collection_id restricted-collection-id
                                                                 :dataset_query (mt/mbql-query categories
                                                                                  {:fields [$id $name]
                                                                                   :order-by [[:asc $id]]})}]
              (let [join-query (mt/mbql-query nil
                                 {:source-table (format "card__%d" venues-card-id)
                                  :joins [{:fields :all
                                           :source-table (format "card__%d" categories-card-id)
                                           :alias "cat"
                                           :condition [:= [:field (mt/id :venues :category_id) {:base-type :type/Integer}]
                                                       [:field (mt/id :categories :id) {:base-type :type/Integer, :join-alias "cat"}]]}]
                                  :limit 2})]
                (is (malli= [:map
                             [:status [:= "failed"]]
                             [:error  [:re  "You do not have permissions to view Card"]]]
                            (mt/user-http-request :rasta :post "dataset" join-query)))))))))))

(deftest api-card-table-join-permissions-test
  (testing "POST /api/dataset should error for card-table join permission violations"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp-copy-of-db
        (mt/with-no-data-perms-for-all-users!
          ;; Block all access to venues table
          (perms/set-table-permission! (perms/all-users-group) (mt/id :venues) :perms/view-data :blocked)
          (perms/set-table-permission! (perms/all-users-group) (mt/id :venues) :perms/create-queries :no)
          ;; Allow access to categories table for the card
          (perms/set-table-permission! (perms/all-users-group) (mt/id :categories) :perms/view-data :unrestricted)
          (perms/set-table-permission! (perms/all-users-group) (mt/id :categories) :perms/create-queries :query-builder)
          (mt/with-temp [:model/Collection collection]
            (perms/grant-collection-read-permissions! (perms/all-users-group) collection)
            (mt/with-temp [:model/Card {categories-card-id :id} {:collection_id (u/the-id collection)
                                                                 :dataset_query (mt/mbql-query categories
                                                                                  {:fields [$id $name]
                                                                                   :order-by [[:asc $id]]})}]
              (let [join-query (mt/mbql-query venues
                                 {:joins [{:fields :all
                                           :source-table (format "card__%d" categories-card-id)
                                           :alias "cat"
                                           :condition [:= $category_id
                                                       [:field (mt/id :categories :id) {:base-type :type/Integer, :join-alias "cat"}]]}]
                                  :limit 2})]
                (is (malli= [:map
                             [:status [:= "failed"]]
                             [:error  [:= "You do not have permissions to run this query."]]]
                            (mt/user-http-request :rasta :post "dataset" join-query)))))))))))

(deftest api-card-source-table-join-permissions-test
  (testing "POST /api/dataset should error for card-as-source with table join permission violations"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp-copy-of-db
        (mt/with-no-data-perms-for-all-users!
          ;; Allow access to venues table for the card
          (perms/set-table-permission! (perms/all-users-group) (mt/id :venues) :perms/view-data :unrestricted)
          (perms/set-table-permission! (perms/all-users-group) (mt/id :venues) :perms/create-queries :query-builder)
          ;; Block all access to categories table
          (perms/set-table-permission! (perms/all-users-group) (mt/id :categories) :perms/view-data :blocked)
          (perms/set-table-permission! (perms/all-users-group) (mt/id :categories) :perms/create-queries :no)
          (mt/with-temp [:model/Collection collection]
            (perms/grant-collection-read-permissions! (perms/all-users-group) collection)
            (mt/with-temp [:model/Card {venues-card-id :id} {:collection_id (u/the-id collection)
                                                             :dataset_query (mt/mbql-query venues
                                                                              {:fields [$id $name $category_id]
                                                                               :order-by [[:asc $id]]
                                                                               :limit 5})}]
              (let [join-query (mt/mbql-query nil
                                 {:source-table (format "card__%d" venues-card-id)
                                  :joins [{:fields :all
                                           :source-table (mt/id :categories)
                                           :alias "cat"
                                           :condition [:= [:field (mt/id :venues :category_id) {:base-type :type/Integer}]
                                                       [:field (mt/id :categories :id) {:base-type :type/Integer, :join-alias "cat"}]]}]
                                  :limit 2})]
                (is (malli= [:map
                             [:status [:= "failed"]]
                             [:error  [:= "You do not have permissions to run this query."]]]
                            (mt/user-http-request :rasta :post "dataset" join-query)))))))))))

(deftest api-card-with-join-table-join-permissions-test
  (testing "POST /api/dataset should error for card-with-join to table permission violations"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp-copy-of-db
        (mt/with-no-data-perms-for-all-users!
          ;; Block all access to checkins table
          (perms/set-table-permission! (perms/all-users-group) (mt/id :checkins) :perms/view-data :blocked)
          (perms/set-table-permission! (perms/all-users-group) (mt/id :checkins) :perms/create-queries :no)
          ;; Allow access to venues and categories tables for the card with join
          (perms/set-table-permission! (perms/all-users-group) (mt/id :venues) :perms/view-data :unrestricted)
          (perms/set-table-permission! (perms/all-users-group) (mt/id :venues) :perms/create-queries :query-builder)
          (perms/set-table-permission! (perms/all-users-group) (mt/id :categories) :perms/view-data :unrestricted)
          (perms/set-table-permission! (perms/all-users-group) (mt/id :categories) :perms/create-queries :query-builder)
          (mt/with-temp [:model/Collection collection]
            (perms/grant-collection-read-permissions! (perms/all-users-group) collection)
            (mt/with-temp [:model/Card {venues-with-join-card-id :id} {:collection_id (u/the-id collection)
                                                                       :dataset_query (mt/mbql-query venues
                                                                                        {:fields [$id $name $category_id]
                                                                                         :joins [{:fields :all
                                                                                                  :source-table (mt/id :categories)
                                                                                                  :alias "cat"
                                                                                                  :condition [:= $category_id
                                                                                                              [:field (mt/id :categories :id) {:base-type :type/Integer, :join-alias "cat"}]]}]
                                                                                         :order-by [[:asc $id]]
                                                                                         :limit 5})}]
              (let [join-query (mt/mbql-query checkins
                                 {:joins [{:fields :all
                                           :source-table (format "card__%d" venues-with-join-card-id)
                                           :alias "venues_card"
                                           :condition [:= $venue_id
                                                       [:field (mt/id :venues :id) {:base-type :type/Integer, :join-alias "venues_card"}]]}]
                                  :limit 2})]
                (is (malli= [:map
                             [:status [:= "failed"]]
                             [:error  [:= "You do not have permissions to run this query."]]]
                            (mt/user-http-request :rasta :post "dataset" join-query)))))))))))

(deftest api-card-with-join-source-table-join-permissions-test
  (testing "POST /api/dataset should error for card-with-join as source with table join permission violations"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp-copy-of-db
        (mt/with-no-data-perms-for-all-users!
          ;; Allow access to venues and categories tables for the card with join
          (perms/set-table-permission! (perms/all-users-group) (mt/id :venues) :perms/view-data :unrestricted)
          (perms/set-table-permission! (perms/all-users-group) (mt/id :venues) :perms/create-queries :query-builder)
          (perms/set-table-permission! (perms/all-users-group) (mt/id :categories) :perms/view-data :unrestricted)
          (perms/set-table-permission! (perms/all-users-group) (mt/id :categories) :perms/create-queries :query-builder)
          ;; Block all access to checkins table
          (perms/set-table-permission! (perms/all-users-group) (mt/id :checkins) :perms/view-data :blocked)
          (perms/set-table-permission! (perms/all-users-group) (mt/id :checkins) :perms/create-queries :no)
          (mt/with-temp [:model/Collection collection]
            (perms/grant-collection-read-permissions! (perms/all-users-group) collection)
            (mt/with-temp [:model/Card {venues-with-join-card-id :id} {:collection_id (u/the-id collection)
                                                                       :dataset_query (mt/mbql-query venues
                                                                                        {:fields [$id $name $category_id]
                                                                                         :joins [{:fields :all
                                                                                                  :source-table (mt/id :categories)
                                                                                                  :alias "cat"
                                                                                                  :condition [:= $category_id
                                                                                                              [:field (mt/id :categories :id) {:base-type :type/Integer, :join-alias "cat"}]]}]
                                                                                         :order-by [[:asc $id]]
                                                                                         :limit 5})}]
              (let [join-query (mt/mbql-query nil
                                 {:source-table (format "card__%d" venues-with-join-card-id)
                                  :joins [{:fields :all
                                           :source-table (mt/id :checkins)
                                           :alias "checkins"
                                           :condition [:= [:field (mt/id :venues :id) {:base-type :type/Integer}]
                                                       [:field (mt/id :checkins :venue_id) {:base-type :type/Integer, :join-alias "checkins"}]]}]
                                  :limit 2})]
                (is (malli= [:map
                             [:status [:= "failed"]]
                             [:error  [:= "You do not have permissions to run this query."]]]
                            (mt/user-http-request :rasta :post "dataset" join-query)))))))))))

(deftest ^:parallel compile-test
  (testing "POST /api/dataset/native"
    (testing "\nCan we fetch a native version of an MBQL query?"
      (is (= {:query  (str "SELECT \"PUBLIC\".\"VENUES\".\"ID\" AS \"ID\", \"PUBLIC\".\"VENUES\".\"NAME\" AS \"NAME\" "
                           "FROM \"PUBLIC\".\"VENUES\"")
              :params nil}
             (mt/user-http-request :crowberto :post 200 "dataset/native"
                                   (assoc (mt/mbql-query venues {:fields [$id $name]})
                                          :pretty false)))))))

(deftest ^:parallel compile-native-query-with-parameters-test
  (testing "POST /api/dataset/native"
    (let [query (mt/native-query
                 {:query         "SELECT * FROM VENUES WHERE NAME = {{name}}"
                  :template-tags {"name" {:id           "name-tag"
                                          :name         "name"
                                          :display-name "Name"
                                          :type         :text}}})]
      (testing "\nTemplate tag values are spliced into the native query"
        (is (= {:query  "SELECT * FROM VENUES WHERE NAME = 'Gadget'"
                :params []}
               (mt/user-http-request :crowberto :post 200 "dataset/native"
                                     (assoc query
                                            :parameters [{:type   :category
                                                          :target [:variable [:template-tag "name"]]
                                                          :value  "Gadget"}]
                                            :pretty false)))))
      (testing "\nA template tag without a value is reported as a missing parameter"
        (is (=? {:cause "Cannot run the query: missing required parameters: #{\"name\"}"}
                (mt/user-http-request :crowberto :post "dataset/native"
                                      (assoc query :pretty false))))))))

(deftest ^:parallel compile-disable-max-results-test
  (testing "POST /api/dataset/native"
    (testing "\nWith disable-max-results? the compiled SQL should not include a LIMIT clause"
      (let [query (-> (mt/mbql-query venues {:fields [$id $name]})
                      (assoc-in [:middleware :disable-max-results?] true)
                      (assoc :pretty false))
            result (mt/user-http-request :crowberto :post 200 "dataset/native" query)]
        (is (not (re-find #"(?i)\bLIMIT\b" (:query result)))
            (str "Expected no LIMIT in SQL, got: " (:query result)))))))

(deftest ^:parallel compile-test-2
  (testing "POST /api/dataset/native"
    (testing "\nCan we fetch a native version of an MBQL query?"
      (testing "\nMake sure parameters are spliced correctly"
        (is (= {:query  ["SELECT"
                         "  \"PUBLIC\".\"CHECKINS\".\"ID\" AS \"ID\""
                         "FROM"
                         "  \"PUBLIC\".\"CHECKINS\""
                         "WHERE"
                         "  \"PUBLIC\".\"CHECKINS\".\"DATE\" = date '2015-11-13'"]
                :params nil}
               (-> (mt/user-http-request :crowberto :post 200 "dataset/native"
                                         (assoc (mt/mbql-query checkins
                                                  {:fields [$id]
                                                   :filter [:= $date "2015-11-13"]})
                                                :pretty false))
                   (update :query #(str/split-lines (driver/prettify-native-form :h2 %))))))))))

(deftest compile-test-3
  (testing "POST /api/dataset/native"
    (testing "\nCan we fetch a native version of an MBQL query?"
      (testing "\nshould require that the user have ad-hoc native perms for the DB"
        (mt/with-temp-copy-of-db
          ;; Give All Users permissions to see the `venues` Table, but not ad-hoc native perms
          (mt/with-no-data-perms-for-all-users!
            (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
            (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :query-builder)
            (is (malli= [:map
                         [:message [:= "You do not have permissions to run this query."]]]
                        (mt/user-http-request :rasta :post "dataset/native"
                                              (mt/mbql-query venues
                                                {:fields [$id $name]}))))))))))

(deftest ^:parallel compile-test-4
  (testing "POST /api/dataset/native"
    (testing "\nCan we fetch a native version of an MBQL query?"
      (testing "We should be able to format the resulting SQL query if desired"
        ;; Note that the following was tested against all driver branches of format-sql and all results were identical.
        (is (= {:query  (str "SELECT\n"
                             "  \"PUBLIC\".\"VENUES\".\"ID\" AS \"ID\",\n"
                             "  \"PUBLIC\".\"VENUES\".\"NAME\" AS \"NAME\"\n"
                             "FROM\n"
                             "  \"PUBLIC\".\"VENUES\"")
                :params nil}
               (mt/user-http-request :crowberto :post 200 "dataset/native"
                                     (assoc
                                      (mt/mbql-query venues {:fields [$id $name]})
                                      :pretty true))))))))

(deftest ^:parallel compile-test-5
  (testing "POST /api/dataset/native"
    (testing "\nCan we fetch a native version of an MBQL query?"
      (testing "The default behavior is to format the SQL"
        (is (= {:query  (str "SELECT\n"
                             "  \"PUBLIC\".\"VENUES\".\"ID\" AS \"ID\",\n"
                             "  \"PUBLIC\".\"VENUES\".\"NAME\" AS \"NAME\"\n"
                             "FROM\n"
                             "  \"PUBLIC\".\"VENUES\"")
                :params nil}
               (mt/user-http-request :crowberto :post 200 "dataset/native"
                                     (mt/mbql-query venues {:fields [$id $name]}))))))))

(deftest ^:parallel pivot-dataset-error-response-test
  (mt/dataset test-data
    (testing "POST /api/dataset/pivot"
      (testing "a failed query returns the usual formatted error response, not an empty body"
        (doseq [[cause query] {"an out-of-range pivot row index"
                               (assoc (qp.pivot.test-util/pivot-query) :pivot_rows [0 1 2 3])

                               "a reference to a nonexistent column"
                               (assoc-in (qp.pivot.test-util/pivot-query) [:query :filter]
                                         [:= [:field Integer/MAX_VALUE nil] 1])}]
          (testing cause
            (let [{:keys [status body]} (mt/user-http-request-full-response :crowberto :post "dataset/pivot" query)]
              (is (contains? #{400 500} status))
              (is (=? {:status "failed"
                       :error  string?}
                      body)))))))))

(deftest ^:parallel parameter-values-test
  (testing "static-list"
    (let [parameter {:values_query_type "list",
                     :values_source_type "static-list",
                     :values_source_config {:values ["foo1" "foo2" "bar"]},
                     :name "Text",
                     :slug "text",
                     :id "89e8bb5f",
                     :type :string/=,
                     :sectionId "string"}]
      (testing "values"
        (is (partial= {:values [["foo1"] ["foo2"] ["bar"]]}
                      (mt/user-http-request :crowberto :post 200
                                            "dataset/parameter/values"
                                            {:parameter parameter}))))
      (testing "search"
        (is (partial= {:values [["foo1"] ["foo2"]]}
                      (mt/user-http-request :crowberto :post 200
                                            "dataset/parameter/search/fo"
                                            {:parameter parameter})))))))

(deftest ^:parallel parameter-values-test-2
  (mt/with-temp [:model/Card {card-id :id} {:database_id (mt/id)
                                            :dataset_query (mt/mbql-query products)}]
    (let [parameter {:values_query_type "list",
                     :values_source_type "card",
                     :values_source_config {:card_id card-id,
                                            :value_field
                                            [:field (mt/id :products :category) nil]},
                     :name "Text 1",
                     :slug "text_1",
                     :id "2487b568",
                     :type :string/=,
                     :sectionId "string"}]
      (testing "card"
        (testing "values"
          (let [values (-> (mt/user-http-request :crowberto :post 200
                                                 "dataset/parameter/values"
                                                 {:parameter parameter})
                           :values set)]
            (is (= #{["Gizmo"] ["Widget"] ["Gadget"] ["Doohickey"]} values))))
        (testing "search"
          (let [values (-> (mt/user-http-request :crowberto :post 200
                                                 "dataset/parameter/search/g"
                                                 {:parameter parameter})
                           :values set)]
            (is (= #{["Gizmo"] ["Widget"] ["Gadget"]} values))))))))

(deftest ^:parallel parameter-values-test-3
  (testing "nil value (current behavior of field values)"
    (let [parameter {:values_query_type "list",
                     :values_source_type nil,
                     :values_source_config {},
                     :name "Text 2",
                     :slug "text_2",
                     :id "707f4bbf",
                     :type :string/=,
                     :sectionId "string"}]
      (testing "values"
        (let [values (-> (mt/user-http-request :crowberto :post 200
                                               "dataset/parameter/values"
                                               {:parameter parameter
                                                :field_ids [(mt/id :products :category)
                                                            (mt/id :people :source)]})
                         :values set)]
          (is (set/subset? #{["Doohickey"] ["Facebook"]} values))))
      (testing "search"
        (let [values (-> (mt/user-http-request :crowberto :post 200
                                               "dataset/parameter/search/g"
                                               {:parameter parameter
                                                :field_ids [(mt/id :products :category)
                                                            (mt/id :people :source)]})
                         :values set)]
          ;; results matched on g, does not include Doohickey (which is in above results)
          (is (set/subset? #{["Widget"] ["Google"]} values))
          (is (not (contains? values ["Doohickey"])))))
      (testing "deduplicates the values returned from multiple fields"
        (let [values (-> (mt/user-http-request :crowberto :post 200
                                               "dataset/parameter/values"
                                               {:parameter parameter
                                                :field_ids [(mt/id :people :source)
                                                            (mt/id :people :source)]})
                         :values)]
          (is (= [["Twitter"] ["Organic"] ["Affiliate"] ["Google"] ["Facebook"]] values)))))))

(deftest parameter-values-test-4
  (testing "fallback to field-values"
    (let [mock-default-result {:values          [["field-values"]]
                               :has_more_values false}]
      (mt/with-dynamic-fn-redefs [api.dataset/parameter-field-values (constantly mock-default-result)]
        (testing "if value-field not found in source card"
          (mt/with-temp [:model/Card {source-card-id :id}]
            (is (= mock-default-result
                   (mt/user-http-request :crowberto :post 200 "dataset/parameter/values"
                                         {:parameter  {:values_source_type   "card"
                                                       :values_source_config {:card_id     source-card-id
                                                                              :value_field (mt/$ids $people.source)}
                                                       :type                 :string/=,
                                                       :name                 "Text"
                                                       :id                   "abc"}})))))
        (testing "if value-field not found in source card"
          (mt/with-temp [:model/Card {source-card-id :id} {:archived true}]
            (is (= mock-default-result
                   (mt/user-http-request :crowberto :post 200 "dataset/parameter/values"
                                         {:parameter  {:values_source_type   "card"
                                                       :values_source_config {:card_id     source-card-id
                                                                              :value_field (mt/$ids $people.source)}
                                                       :type                 :string/=,
                                                       :name                 "Text"
                                                       :id                   "abc"}})))))))))

(deftest ^:parallel parameter-values-join-aliased-value-field-test
  (testing "value_field referencing a joined column of the source model returns values instead of 400 (#75407)"
    (let [mp                (mt/metadata-provider)
          venues-table      (lib.metadata/table mp (mt/id :venues))
          categories-table  (lib.metadata/table mp (mt/id :categories))
          venue-category-id (lib.metadata/field mp (mt/id :venues :category_id))
          categories-id     (lib.metadata/field mp (mt/id :categories :id))
          source-query      (lib/join (lib/query mp venues-table)
                                      (lib/join-clause categories-table
                                                       [(lib/= venue-category-id categories-id)]))]
      (mt/with-temp [:model/Card {card-id :id} (mt/card-with-source-metadata-for-query source-query)]
        (binding [custom-values/*max-rows* 3]
          (let [parameter {:name                 "Category name"
                           :slug                 "category_name"
                           :id                   (str (random-uuid))
                           :type                 :string/=
                           :values_query_type    :list
                           :values_source_type   :card
                           :values_source_config {:card_id     card-id
                                                  :value_field [:field "Categories__NAME" {:base-type :type/Text}]}}
                values    (->> (mt/user-http-request :crowberto :post 200 "dataset/parameter/values"
                                                     {:parameter parameter :field_ids []})
                               :values
                               (map first)
                               set)]
            (is (= #{"American" "Artisan" "Asian"} values))))))))

(deftest ^:parallel parameter-remapping-test
  (testing "field values"
    (let [parameter {:values_query_type    "list"
                     :values_source_type   nil
                     :values_source_config {}
                     :name                 "ID 2"
                     :slug                 "id_2"
                     :id                   "707f4bbf"
                     :type                 "id"
                     :sectionId            "string"}
          body      {:parameter parameter
                     :field_ids [(mt/id :people :id)]
                     :value     1}]
      (is (= [1 "Hudson Borer"]
             (mt/user-http-request :crowberto :post 200 "dataset/parameter/remapping" body)))))
  (testing "static list"
    (let [parameter {:name                 "Static Category label"
                     :id                   "list-param-id"
                     :type                 "category"
                     :values_source_type   "static-list"
                     :values_source_config {:values [["A frican" "Af"]
                                                     ["American" "Am"]
                                                     ["A   sian" "As"]]}}
          body      {:parameter parameter
                     :field_ids [(mt/id :people :name)]
                     :value     "A   sian"}]
      (is (= ["A   sian" "As"]
             (mt/user-http-request :crowberto :post 200 "dataset/parameter/remapping" body))))))

(deftest ^:parallel adhoc-mbql5-query-test
  (testing "POST /api/dataset"
    (testing "Should be able to run an ad-hoc MBQL 5 query (#39024)"
      (let [metadata-provider (mt/metadata-provider)
            venues            (lib.metadata/table metadata-provider (mt/id :venues))
            query             (-> (lib/query metadata-provider venues)
                                  (lib/order-by (lib.metadata/field metadata-provider (mt/id :venues :id)))
                                  (lib/limit 2))]
        (is (=? {:data {:rows [[1 "Red Medicine" 4 10.0646 -165.374 3]
                               [2 "Stout Burgers & Beers" 11 34.0996 -118.329 2]]}}
                (mt/user-http-request :crowberto :post 202 "dataset" query)))))))

(mt/defdataset boolean-like-strings
  [["ratings"
    [{:field-name "isactive", :base-type :type/Text}]
    [["true"] ["true"] ["false"]]]])

(deftest ^:parallel filter-text-column-on-boolean-like-string-test
  (testing "filtering a text column on the literal string \"true\" should not coerce it to a boolean (#80004)"
    (mt/dataset boolean-like-strings
      (let [mp (mt/metadata-provider)
            ratings           (lib.metadata/table mp (mt/id :ratings))
            isactive          (lib.metadata/field mp (mt/id :ratings :isactive))
            query             (-> (lib/query mp ratings)
                                  (lib/filter (lib/= isactive "true")))]
        (is (=? {:status   "completed"
                 :row_count 2
                 :data      {:rows [[1 "true"] [2 "true"]]}}
                (mt/user-http-request :crowberto :post 202 "dataset" query))))))
  (testing "filtering a boolean column on an actual boolean should still work"
    (mt/dataset places-cam-likes
      (let [mp (mt/metadata-provider)
            places            (lib.metadata/table mp (mt/id :places))
            liked             (lib.metadata/field mp (mt/id :places :liked))
            query             (-> (lib/query mp places)
                                  (lib/filter (lib/= liked true)))]
        (is (=? {:status   "completed"
                 :row_count 2
                 :data      {:rows [[1 "Tempest" true] [2 "Bullit" true]]}}
                (mt/user-http-request :crowberto :post 202 "dataset" query)))))))

(deftest ^:parallel mbql5-query-convert-to-native-test
  (testing "POST /api/dataset/native"
    (testing "Should be able to convert an MBQL 5 query to native (#39024)"
      (let [metadata-provider (mt/metadata-provider)
            venues            (lib.metadata/table metadata-provider (mt/id :venues))
            query             (-> (lib/query metadata-provider venues)
                                  (lib/order-by (lib.metadata/field metadata-provider (mt/id :venues :id)))
                                  (lib/limit 2))]
        (is (=? {:query
                 ["SELECT"
                  "  \"PUBLIC\".\"VENUES\".\"ID\" AS \"ID\","
                  "  \"PUBLIC\".\"VENUES\".\"NAME\" AS \"NAME\","
                  "  \"PUBLIC\".\"VENUES\".\"CATEGORY_ID\" AS \"CATEGORY_ID\","
                  "  \"PUBLIC\".\"VENUES\".\"LATITUDE\" AS \"LATITUDE\","
                  "  \"PUBLIC\".\"VENUES\".\"LONGITUDE\" AS \"LONGITUDE\","
                  "  \"PUBLIC\".\"VENUES\".\"PRICE\" AS \"PRICE\""
                  "FROM"
                  "  \"PUBLIC\".\"VENUES\""
                  "ORDER BY"
                  "  \"PUBLIC\".\"VENUES\".\"ID\" ASC"
                  "LIMIT"
                  "  2"],
                 :params nil}
                (-> (mt/user-http-request :crowberto :post 200 "dataset/native" query)
                    (update :query (fn [s]
                                     (some->> s
                                              (driver/prettify-native-form :h2)
                                              str/split-lines))))))))))

(deftest ^:parallel mbql5-query-convert-to-native-disable-default-limit-test
  (testing "POST /api/dataset/native"
    (testing "MBQL 5 query should compile to SQL without a LIMIT clause"
      (let [metadata-provider (mt/metadata-provider)
            venues            (lib.metadata/table metadata-provider (mt/id :venues))
            query             (lib/query metadata-provider venues)]
        (is (not (re-find #"(?i)\bLIMIT\b" (:query (mt/user-http-request :crowberto :post 200 "dataset/native" query))))
            "Expected no LIMIT in SQL")))))

(deftest ^:parallel format-export-middleware-test
  (testing "The `:format-export?` query processor middleware has the intended effect on file exports."
    (let [q             {:database (mt/id)
                         :type     :native
                         :native   {:query "SELECT 2000 AS number, '2024-03-26'::DATE AS date;"}}
          output-helper {:csv  (fn [output] (->> output csv/read-csv last))
                         :json (fn [output] (->> output (map (juxt :NUMBER :DATE)) last))}]
      (doseq [[export-format apply-formatting? expected] [[:csv true ["2,000" "March 26, 2024"]]
                                                          [:csv false ["2000" "2024-03-26"]]
                                                          [:json true ["2,000" "March 26, 2024"]]
                                                          [:json false [2000 "2024-03-26"]]]]
        (testing (format "export_format %s yields expected output for %s exports." apply-formatting? export-format)
          (is (= expected
                 (->> (mt/user-http-request
                       :crowberto :post 200
                       (format "dataset/%s" (name export-format))
                       {:query q, :format_rows apply-formatting?})
                      ((get output-helper export-format))))))))))

(deftest pivot-exports-ignore-query-constraints
  (testing "POST /api/dataset/:format with pivot-results=true"
    (testing "Downloading pivot CSV/JSON/XLSX results shouldn't be subject to the default query constraints"
      (mt/with-dynamic-fn-redefs [qp.constraints/default-query-constraints (constantly {:max-results 10, :max-results-bare-rows 10})]
        (let [query {:database   (mt/id)
                     :type       :query
                     :query      {:source-table (mt/id :venues)
                                  :breakout     [[:field (mt/id :venues :name) nil]
                                                 [:field (mt/id :venues :category_id) nil]]
                                  :aggregation  [[:count]]}
                     :middleware {:pivot? true}}
              result (mt/user-http-request :crowberto :post 200 "dataset/csv"
                                           {:query query})]
          ;; The venues table has 100+ rows, so we should get more than default constraints (10)
          (is (> (count (csv/read-csv result)) 10)))))))

(deftest ^:parallel query-metadata-test
  (testing "MBQL query"
    (is (=? {:databases [{:id (mt/id)}]
             :tables    [{:id (mt/id :products)}]
             :fields    empty?}
            (mt/user-http-request :crowberto :post 200 "dataset/query_metadata"
                                  (mt/mbql-query products)))))
  (testing "Parameterized native query"
    (is (=? {:databases [{:id (mt/id)}]
             :tables    empty?
             :fields    [{:id (mt/id :people :id)}]}
            (mt/user-http-request :crowberto :post 200 "dataset/query_metadata"
                                  {:database (mt/id)
                                   :type     :native
                                   :native   {:query "SELECT COUNT(*) FROM people WHERE {{id}}"
                                              :template-tags
                                              {"id" {:name         "id"
                                                     :display-name "Id"
                                                     :type         :dimension
                                                     :field-id     (mt/id :people :id)
                                                     :widget-type  :id
                                                     :default      nil}}}})))))

(deftest ^:parallel query-metadata-source-card-matches-its-query-test
  (testing "A source Card brings the same metadata as its query, plus the Card itself"
    (let [mp    (mt/metadata-provider)
          query (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
      (mt/with-temp [:model/Card {card-id :id} (mt/card-with-metadata {:dataset_query query})]
        (let [query-metadata (fn [query]
                               (-> (mt/user-http-request :crowberto :post 200 "dataset/query_metadata"
                                                         (dissoc query :lib/metadata))
                                   (update :tables (partial map #(dissoc % :view_count)))))
              card-query     (lib/query mp (lib.metadata/card mp card-id))]
          (is (= (assoc (query-metadata query) :cards [])
                 (update (query-metadata card-query) :cards #(remove (comp #{card-id} :id) %))))
          (is (=? {:cards [{:id card-id}]}
                  (query-metadata card-query))))))))

(defn- card-with-result-metadata [query]
  {:dataset_query   query
   :result_metadata (-> (mt/user-http-request :crowberto :post 202 "dataset" (dissoc query :lib/metadata))
                        :data :results_metadata :columns)})

(deftest ^:parallel query-metadata-source-card-implicit-join-fk-field-test
  (testing "Columns a source Card joined implicitly bring the FK Field they were joined through, also when nested"
    (let [mp           (mt/metadata-provider)
          orders-query (lib/query mp (lib.metadata/table mp (mt/id :orders)))
          category     (m/find-first #(and (= (:id %) (mt/id :products :category))
                                           (= (:fk-field-id %) (mt/id :orders :product_id)))
                                     (lib/visible-columns orders-query))]
      (mt/with-temp [:model/Card {card-id :id} (card-with-result-metadata (lib/with-fields orders-query [category]))]
        (mt/with-temp [:model/Card {nested-id :id} (card-with-result-metadata
                                                    (lib/query mp (lib.metadata/card mp card-id)))]
          (doseq [card-id [card-id nested-id]]
            (is (=? {:fields [{:id (mt/id :orders :product_id)}]
                     :tables [{:id (mt/id :products)}]}
                    (mt/user-http-request :crowberto :post 200 "dataset/query_metadata"
                                          (dissoc (lib/query mp (lib.metadata/card mp card-id)) :lib/metadata))))))))))

(deftest dataset-query-metadata-with-archived-and-deleted-source-card-test
  (testing "Don't throw an error if source card is deleted (#48461)"
    (mt/with-temp
      [:model/Card {card-id-1 :id} (mt/card-with-metadata {:dataset_query (mt/mbql-query products)})
       :model/Card {card-id-2 :id} (mt/card-with-metadata
                                    {:table_id      (mt/id :products)
                                     :dataset_query {:database (mt/id)
                                                     :type     :query
                                                     :query    {:source-table (str "card__" card-id-1)}}})]
      (letfn [(query-metadata [expected-status card-id]
                (-> (mt/user-http-request :crowberto :post expected-status
                                          "dataset/query_metadata"
                                          {:type     :query
                                           :query    {:source-table (str "card__" card-id)}
                                           :database (mt/id)})
                    (api.test-util/select-query-metadata-keys-for-debugging)))]
        (api.test-util/before-and-after-deleted-card
         card-id-1
         #(testing "Before delete"
            (doseq [card-id [card-id-1 card-id-2]]
              (is (=?
                   {:fields    empty?
                    :tables    [{:id (mt/id :products)}]
                    :cards     [{:id card-id}]
                    :databases [{:id (mt/id) :engine string?}]}
                   (query-metadata 200 card-id)))))
         #(testing "After delete"
            ;; card-id-1 is deleted, so querying it as a source returns no cards
            (is (=?
                 {:fields    empty?
                  :tables    empty?
                  :cards     empty?
                  :databases [{:id (mt/id) :engine string?}]}
                 (query-metadata 200 card-id-1)))
            ;; card-id-2 still exists, so querying it as a source still works
            (is (=?
                 {:fields    empty?
                  :tables    [{:id (mt/id :products)}]
                  :cards     [{:id card-id-2}]
                  :databases [{:id (mt/id) :engine string?}]}
                 (query-metadata 200 card-id-2)))))))))

(deftest published-table-does-not-grant-database-access-oss-test
  (testing "POST /api/dataset in OSS: published table access does NOT grant database access"
    (mt/with-premium-features #{}
      (mt/with-restored-data-perms-for-group! (u/the-id (perms/all-users-group))
        (t2/with-transaction [_conn nil {:rollback-only true}]
          (let [[{user-id :id}] (user/create-users! [{:email "oss-db-access-test@example.com"}])
                [collection]  (collection/create-collections! [{:name "Published Tables"}])]
            ;; Publish the venues table into this collection
            (t2/insert! :model/TableUserSettings {:table_id      (mt/id :venues)
                                                  :is_published  true
                                                  :collection_id (u/the-id collection)})
            (let [all-users (perms/all-users-group)]
              ;; Set database-level permissions first to establish baseline
              (perms/set-database-permission! all-users (mt/id) :perms/view-data :unrestricted)
              (perms/set-database-permission! all-users (mt/id) :perms/create-queries :no)
              ;; Grant collection read permission - gives create-queries via published table mechanism in EE
              (perms/grant-collection-read-permissions! all-users (u/the-id collection))
              ;; Set table-level permissions
              (perms/set-table-permission! all-users (mt/id :venues) :perms/view-data :unrestricted)
              (perms/set-table-permission! all-users (mt/id :venues) :perms/create-queries :no)
              ;; In OSS: published tables don't grant database access, so user gets a permission error
              (testing "Query should be blocked because OSS doesn't grant database access via published tables"
                (is (malli= [:map
                             [:status [:= "failed"]]
                             [:error  [:= "You do not have permissions to run this query."]]]
                            (mt/with-current-user user-id
                              (mt/user-http-request user-id :post "dataset"
                                                    (mt/mbql-query venues {:limit 1})))))))))))))

(deftest query-metadata-sensitive-fields-test
  (testing "POST /api/dataset/query_metadata"
    (mt/with-temp-vals-in-db :model/Field (mt/id :venues :price) {:visibility_type :sensitive}
      (testing "sensitive fields are excluded by default"
        (let [result (mt/user-http-request :crowberto :post 200 "dataset/query_metadata"
                                           (mt/mbql-query venues))]
          (is (not (some #(= (:id %) (mt/id :venues :price))
                         (->> result :tables (mapcat :fields))))
              "Sensitive field should NOT be included by default")))
      (testing "sensitive fields are included when :settings :include-sensitive-fields is true"
        (let [result (mt/user-http-request :crowberto :post 200 "dataset/query_metadata"
                                           (assoc (mt/mbql-query venues)
                                                  :settings {:include_sensitive_fields true}))]
          (is (some #(= (:id %) (mt/id :venues :price))
                    (->> result :tables (mapcat :fields)))
              "Sensitive field SHOULD be included when :settings :include-sensitive-fields is true")))
      (testing "sensitive fields are excluded for users who can't edit the table's metadata, even when requested"
        (let [result (mt/user-http-request :rasta :post 200 "dataset/query_metadata"
                                           (assoc (mt/mbql-query venues)
                                                  :settings {:include_sensitive_fields true}))]
          (is (seq (->> result :tables (mapcat :fields))))
          (is (not (some #(= (:id %) (mt/id :venues :price))
                         (->> result :tables (mapcat :fields))))))))))

(deftest native-form-requires-native-query-perms-test
  (testing "POST /api/dataset only returns the compiled query in `:native_form` to users with native query perms"
    (mt/with-no-data-perms-for-all-users!
      (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
      (doseq [[create-queries expected] {:query-builder-and-native some?
                                         :query-builder            nil?}]
        (testing (format "with %s" create-queries)
          (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries create-queries)
          (let [response (mt/user-http-request :rasta :post 202 "dataset" (mt/mbql-query venues {:limit 1}))]
            (is (= "completed" (:status response)))
            (is (expected (get-in response [:data :native_form])))))))))

(deftest card-query-native-form-requires-native-query-perms-test
  (testing "POST /api/card/:id/query doesn't return the compiled query to users without native query perms"
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query venues {:limit 1})}]
      (mt/with-no-data-perms-for-all-users!
        (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
        (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :no)
        (let [response (mt/user-http-request :rasta :post 202 (format "card/%d/query" card-id))]
          (is (= "completed" (:status response)))
          (is (nil? (get-in response [:data :native_form]))))))))

(defn- orders-count-query
  "The instance form of [[external-orders-count-query]]."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/filter (lib/> (lib.metadata/field mp (mt/id :orders :total)) 10))
        (lib/aggregate (lib/count)))))

(def ^:private external-orders-count-query
  {:lib/type "mbql/query"
   :database "test-data (h2)"
   :stages   [{:lib/type     "mbql.stage/mbql"
               :source-table ["test-data (h2)" "PUBLIC" "ORDERS"]
               :filters      [[">" {} ["field" {} ["test-data (h2)" "PUBLIC" "ORDERS" "TOTAL"]] 10]]
               :aggregation  [["count" {}]]}]})

(defn- products-by-category-query
  "The instance form of [[external-products-by-category-query]]."
  []
  (-> (lib/native-query (mt/metadata-provider) "SELECT * FROM PRODUCTS WHERE {{category}}")
      (lib/with-template-tags {"category" {:id           "category"
                                           :name         "category"
                                           :display-name "Category"
                                           :type         :dimension
                                           :widget-type  :string/=
                                           :field-id     (mt/id :products :category)}})))

(def ^:private external-products-by-category-query
  {:lib/type "mbql/query"
   :database "test-data (h2)"
   :stages   [{:lib/type      "mbql.stage/native"
               :native        "SELECT * FROM PRODUCTS WHERE {{category}}"
               :template-tags [{:id           "category"
                                :name         "category"
                                :display-name "Category"
                                :type         "dimension"
                                :widget-type  "string/="
                                :field-id     ["test-data (h2)" "PUBLIC" "PRODUCTS" "CATEGORY"]}]}]})

(deftest external-query-test
  (testing "MBQL query"
    (is (->> {:query (lib/prepare-for-serialization (orders-count-query))}
             (mt/user-http-request :crowberto :post 200 "dataset/external")
             :query
             (lib/normalize ::lib.schema/external-query)
             (lib.equality/= (lib/normalize ::lib.schema/external-query external-orders-count-query)))))
  (testing "native query"
    (is (->> {:query (lib/prepare-for-serialization (products-by-category-query))}
             (mt/user-http-request :crowberto :post 200 "dataset/external")
             :query
             (lib/normalize ::lib.schema/external-query)
             (lib.equality/= (lib/normalize ::lib.schema/external-query external-products-by-category-query))))))

(deftest instance-query-test
  (testing "MBQL query"
    (is (->> {:query external-orders-count-query}
             (mt/user-http-request :crowberto :post 200 "dataset/instance")
             :query
             (lib/normalize ::lib.schema/query)
             (lib.equality/= (orders-count-query)))))
  (testing "native query"
    (is (->> {:query external-products-by-category-query}
             (mt/user-http-request :crowberto :post 200 "dataset/instance")
             :query
             (lib/normalize ::lib.schema/query)
             (lib.equality/= (products-by-category-query))))))
