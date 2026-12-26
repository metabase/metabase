(ns ^:mb/driver-tests metabase.driver.bigquery-cloud-sdk-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase.driver.bigquery-cloud-sdk-test]}
                                                            metabase.test.data/query          {:namespaces [metabase.driver.bigquery-cloud-sdk-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.driver.bigquery-cloud-sdk-test]}}}}}}
  (:require
   [clojure.core.async :as a]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.driver.bigquery-cloud-sdk :as bigquery]
   [metabase.driver.bigquery-cloud-sdk.common :as bigquery.common]
   [metabase.driver.bigquery-cloud-sdk.workspaces :as bigquery.ws]
   [metabase.driver.common.table-rows-sample :as table-rows-sample]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sync :as driver.s]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.pipeline :as qp.pipeline]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.test :as qp]
   [metabase.sync.core :as sync]
   [metabase.sync.field-values :as sync.field-values]
   [metabase.test :as mt]
   [metabase.test.data.bigquery-cloud-sdk :as bigquery.tx]
   [metabase.test.data.impl :as data.impl]
   [metabase.test.data.interface :as tx]
   [metabase.test.data.sql :as sql.tx]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli.schema :as ms]
   [metabase.util.match :as match]
   [metabase.warehouse-schema.field-values.distinct-batch :as distinct-batch]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [toucan2.core :as t2])
  (:import
   (com.google.auth.oauth2 AccessToken #_ExternalAccountCredentials GoogleCredentials)
   (com.google.cloud.bigquery BigQuery BigQueryException Field FieldValue FieldValue$Attribute FieldValueList JobId LegacySQLTypeName QueryJobConfiguration Schema TableResult)
   (com.google.cloud.http HttpTransportOptions)))

(set! *warn-on-reflection* true)

(deftest default-schema-test
  (mt/test-driver :bigquery-cloud-sdk
    (is (nil? (driver.sql/default-schema :bigquery-cloud-sdk (lib.metadata/database (mt/metadata-provider)))))))

(defn ^:private get-test-data-name
  []
  (bigquery.tx/test-dataset-id
   (tx/get-dataset-definition (or data.impl/*dbdef-used-to-create-db*
                                  (tx/default-dataset :bigquery-cloud-sdk)))))

(defn- fmt-table-name
  [table-name]
  (format "%s.%s" (get-test-data-name) table-name))

(defn- drop-table-if-exists!
  [table-name]
  (bigquery.tx/execute! (format "DROP TABLE IF EXISTS `%s`;" (fmt-table-name table-name))))

(deftest ^:parallel exactly-named-datasets-agrees-with-scan-test
  (testing "a filter of plain names selects exactly the datasets a scan of the whole project would keep"
    (let [universe ["orders" "orders_v2" "ORDERS" "public" "public_archive" "a_b" "x1"]]
      (doseq [patterns ["orders" "ORDERS" "orders,public" "  orders , public  " "a_b" "x1,orders_v2"
                        ;; naming something absent is fine -- it just selects nothing
                        "not_a_dataset" "orders,not_a_dataset"]]
        (testing (pr-str patterns)
          (let [named (#'bigquery/exactly-named-datasets {:dataset-filters-type     "inclusion"
                                                          :dataset-filters-patterns patterns})]
            (is (some? named)
                "should be recognized as naming its datasets outright")
            ;; only names that exist can come back from a lookup, so compare within the universe
            (is (= (set (filter #(driver.s/include-schema? patterns nil %) universe))
                   (set (filter (set universe) named)))))))))
  (testing "a dataset named twice is looked up once, as a scan would yield it once"
    (is (= ["orders" "public"]
           (#'bigquery/exactly-named-datasets {:dataset-filters-type     "inclusion"
                                               :dataset-filters-patterns "orders,public,orders"}))))
  (testing "filters that a name lookup cannot answer fall through to a scan"
    (doseq [[patterns why] {"orders*"        "wildcard"
                            "*"              "wildcard"
                            "a,b*"           "wildcard in one segment"
                            "crazy\\*schema" "escaped asterisk is not a legal dataset ID"
                            "_hidden"        "leading underscore means hidden; a scan never lists it"
                            "orders,_hidden" "one hidden name is enough to need a scan"
                            ""               "blank means include everything"
                            nil              "blank means include everything"}]
      (testing why
        (is (nil? (#'bigquery/exactly-named-datasets {:dataset-filters-type     "inclusion"
                                                      :dataset-filters-patterns patterns}))))))
  (testing "only inclusion filters name datasets; anything else needs a scan"
    (doseq [filters-type ["exclusion" "all" nil]]
      (testing (pr-str filters-type)
        (is (nil? (#'bigquery/exactly-named-datasets {:dataset-filters-type     filters-type
                                                      :dataset-filters-patterns "orders"})))))))

(deftest ^:parallel sanity-check-test
  (mt/test-driver
    :bigquery-cloud-sdk
    (mt/dataset
      test-data
      (is (seq (mt/rows
                (mt/run-mbql-query orders {:limit 1})))))))

(defn- service-account-json
  [& {:as extra}]
  (json/encode (merge {:type         "service_account"
                       :project_id   "test-project"
                       :client_email "test@test-project.iam.gserviceaccount.com"}
                      extra)))

;; (defn- credential-config-json
;;   "A Workload Identity Federation credential configuration, as `gcloud iam workload-identity-pools create-cred-config`
;;   writes it for a Kubernetes projected service account token."
;;   [& {:as extra}]
;;   (json/encode (merge {:type                              "external_account"
;;                        :audience                          (str "//iam.googleapis.com/projects/123456/locations/global/"
;;                                                                "workloadIdentityPools/metabase/providers/aks")
;;                        :subject_token_type                "urn:ietf:params:oauth:token-type:jwt"
;;                        :token_url                         "https://sts.googleapis.com/v1/token"
;;                        :service_account_impersonation_url (str "https://iamcredentials.googleapis.com/v1/projects/-/"
;;                                                                "serviceAccounts/metabase@my-project.iam.gserviceaccount.com"
;;                                                                ":generateAccessToken")
;;                        :credential_source                 {:file "/var/run/secrets/tokens/gcp-token"}}
;;                       extra)))

;; (defn- azure-imds-credential-source
;;   "A `credential_source` that fetches the subject token from the Azure instance metadata service."
;;   []
;;   {:url     (str "http://169.254.169.254/metadata/identity/oauth2/token"
;;                  "?api-version=2018-02-01&resource=api://metabase")
;;    :headers {:Metadata "True"}
;;    :format  {:type "json", :subject_token_field_name "access_token"}})

(deftest ^:parallel connection-hosts-test
  (testing "the fixed vendor endpoints are reported even when nothing is configured"
    (is (= #{"bigquery.googleapis.com" "oauth2.googleapis.com"}
           (set (driver/connection-hosts :bigquery-cloud-sdk
                                         {:service-account-json (service-account-json)})))))
  (testing "the alternate hostname replaces the API endpoint (it is a URL, not a bare host)"
    (is (= #{"bq.internal" "oauth2.googleapis.com"}
           (set (driver/connection-hosts :bigquery-cloud-sdk
                                         {:host                 "https://bq.internal:9999"
                                          :service-account-json (service-account-json)})))))
  (testing "`token_uri` from the service account JSON is fetched by Metabase, so it counts as a connection host"
    ;; `ServiceAccountCredentials/fromStream` honors `token_uri`, so the credentials blob -- not just `:host` --
    ;; decides where Metabase POSTs a signed JWT.
    (is (= #{"bigquery.googleapis.com" "sts.internal"}
           (set (driver/connection-hosts
                 :bigquery-cloud-sdk
                 {:service-account-json (service-account-json :token_uri "http://sts.internal/token")})))))
  ;; credential-config disabled for now until we can confirm it works
  ;; (testing "every URL in a credential configuration file is somewhere Metabase connects to while authenticating"
  ;;   (is (= #{"bigquery.googleapis.com" "sts.googleapis.com" "iamcredentials.googleapis.com"}
  ;;          (set (driver/connection-hosts :bigquery-cloud-sdk
  ;;                                        {:auth-mode "credential-config"
  ;;                                         :credential-config-json (credential-config-json)}))))
  ;;   (is (= #{"bigquery.googleapis.com" "sts.googleapis.com" "iamcredentials.googleapis.com" "169.254.169.254"}
  ;;          (set (driver/connection-hosts
  ;;                :bigquery-cloud-sdk
  ;;                {:auth-mode "credential-config"
  ;;                 :credential-config-json (credential-config-json :credential_source (azure-imds-credential-source))})))))
  ;; (testing "Application Default Credentials come from the server's environment, so only the API endpoint is reported"
  ;;   (is (= #{"bigquery.googleapis.com"}
  ;;          (set (driver/connection-hosts :bigquery-cloud-sdk {:auth-mode "credential-config"})))))
  ;; (testing "credentials we cannot read fail closed rather than reporting only the endpoints we can see"
  ;;   (is (thrown? Exception
  ;;                (driver/connection-hosts :bigquery-cloud-sdk {:service-account-json "{not json"})))
  ;;   (is (thrown? Exception
  ;;                (driver/connection-hosts :bigquery-cloud-sdk {:auth-mode "credential-config"
  ;;                                                              :credential-config-json "{not json"}))))
  )

(deftest client-honors-network-policy-test
  (testing "the network policy is enforced when the client is built, not only when the database is saved"
    ;; BigQuery is not a `:sql-jdbc` driver, so it has no connection pool to re-check the details on the way out.
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Cannot connect to a private or internal network address"
           (#'bigquery/database-details->client {:host                 "https://169.254.169.254"
                                                 :service-account-json (service-account-json)})))
      ;; (testing "including where a credential configuration file would fetch its subject token from"
      ;;   (is (thrown-with-msg?
      ;;        clojure.lang.ExceptionInfo
      ;;        #"Cannot connect to a private or internal network address"
      ;;        (#'bigquery/database-details->client
      ;;         {:project-id             "my-project"
      ;;          :auth-mode              "credential-config"
      ;;          :credential-config-json (credential-config-json :credential_source (azure-imds-credential-source))}))))
      )))

(deftest client-auth-mode-test
  ;; `GOOGLE_CLOUD_PROJECT` is where the Google SDK looks first for the server's default project, so setting it pins
  ;; down what credentials that carry no project of their own fall back to, whatever the machine running the tests
  ;; has configured.
  (mt/with-temp-system-property! ["GOOGLE_CLOUD_PROJECT" "env-project"]
    ;; (testing "a credential configuration file (Workload Identity Federation) builds a client"
    ;;   (let [details {:credential-config-json (credential-config-json)
    ;;                  :auth-mode              "credential-config"}
    ;;         client  (#'bigquery/database-details->client (assoc details :billing-project-id "billing"))]
    ;;     (is (instance? ExternalAccountCredentials (.getCredentials (.getOptions ^BigQuery client))))
    ;;     (testing "whose jobs run in the billing project when one is set"
    ;;       (is (= "billing" (.getProjectId (.getOptions ^BigQuery client)))))
    ;;     (testing "and in the server's default project otherwise"
    ;;       (is (= "env-project"
    ;;              (.getProjectId (.getOptions ^BigQuery (#'bigquery/database-details->client details))))))))
    (testing "with neither file, the server's Application Default Credentials build the client"
      (let [adc (GoogleCredentials/create (AccessToken. "token" nil))]
        (mt/with-dynamic-fn-redefs [bigquery.common/application-default-credentials (constantly adc)]
          (let [client (#'bigquery/database-details->client {:project-id "data"
                                                             :auth-mode  "application-default"})]
            (is (identical? adc (.getCredentials (.getOptions ^BigQuery client))))
            (is (= "env-project" (.getProjectId (.getOptions ^BigQuery client))))))))))

(deftest can-connect?-test
  (mt/test-driver :bigquery-cloud-sdk
    (let [db-details (:details (mt/db))
          fake-proj-id "definitely-not-a-real-project-id-way-no-how"
          fake-dataset-id "definitely-not-a-real-dataset-id-way-no-how"]
      (testing "can-connect? returns true in the happy path"
        (is (true? (driver/can-connect? :bigquery-cloud-sdk db-details))))
      (testing "can-connect? returns false for bogus credentials"
        (is (false? (driver/can-connect? :bigquery-cloud-sdk (assoc db-details :project-id fake-proj-id)))))
      (testing "can-connect? returns true for a valid dataset-id even with no tables"
        (mt/with-dynamic-fn-redefs [bigquery/describe-database-tables (fn [& _]
                                                                        [])]
          (is (true? (driver/can-connect? :bigquery-cloud-sdk db-details)))))
      (testing "can-connect? returns an appropriate exception message if no datasets are found"
        (is (thrown-with-msg? Exception
                              #"Looks like we cannot find any matching datasets."
                              (driver/can-connect? :bigquery-cloud-sdk
                                                   (assoc db-details :dataset-filters-patterns fake-dataset-id))))))))

(deftest ^:parallel table-rows-sample-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "without worrying about pagination"
      (is (= [[1 "Red Medicine"]
              [2 "Stout Burgers & Beers"]
              [3 "The Apple Pan"]
              [4 "Wurstküche"]
              [5 "Brite Spot Family Restaurant"]]
             (->> (table-rows-sample/table-rows-sample (t2/select-one :model/Table :id (mt/id :venues))
                                                       [(t2/select-one :model/Field :id (mt/id :venues :id))
                                                        (t2/select-one :model/Field :id (mt/id :venues :name))]
                                                       (constantly conj))
                  (sort-by first)
                  (take 5)))))))

(deftest ^:parallel table-rows-sample-test-2
  (mt/test-driver :bigquery-cloud-sdk
    ;; the initial dataset isn't realized until it's used the first time. because of that,
    ;; we don't care how many pages it took to load this dataset above. it will be a large
    ;; number because we're just tracking the number of times `get-query-results` gets invoked.
    (testing "with pagination"
      (let [pages-retrieved (atom 0)
            page-callback   (fn [] (swap! pages-retrieved inc))]
        (binding [bigquery/*page-size*     25
                  bigquery/*page-callback* page-callback]
          (let [results (->> (table-rows-sample/table-rows-sample (t2/select-one :model/Table :id (mt/id :venues))
                                                                  [(t2/select-one :model/Field :id (mt/id :venues :id))
                                                                   (t2/select-one :model/Field :id (mt/id :venues :name))]
                                                                  (constantly conj))
                             (sort-by first)
                             (take 5))]
            (is (= [[1 "Red Medicine"]
                    [2 "Stout Burgers & Beers"]
                    [3 "The Apple Pan"]
                    [4 "Wurstküche"]
                    [5 "Brite Spot Family Restaurant"]]
                   (take 5 results)))
            (testing "results are not duplicated when pagination occurs (#45953)"
              (is (= (count results) (count (distinct results)))))
            ;; the `(sort-by)` above will cause the entire resultset to be realized, so
            ;; we want to make sure that it really did retrieve 25 rows per request
            ;; this only works if the timeout has been temporarily set to 0 (see above)

            ;; TODO Temporarily disabling due to flakiness (#33140)
            #_(is (= 4 @pages-retrieved))))))))

(def ^:private ^"[Lcom.google.cloud.bigquery.Field;" no-fields
  (make-array Field 0))

(defn- field-value-list
  "A `FieldValueList` of `cells` with no backing schema (rows from `tabledata.list` are matched by position)."
  ^FieldValueList [cells]
  (FieldValueList/of ^java.util.List (vec cells) no-fields))

(defn- prim-cell
  "A primitive (scalar) `FieldValue`, as `tabledata.list` returns them (everything comes back as a String)."
  ^FieldValue [v]
  (FieldValue/of FieldValue$Attribute/PRIMITIVE v))

(defn- repeated-cell
  "A REPEATED `FieldValue` wrapping `cells` (a `FieldValueList`), as nested/array columns come back."
  ^FieldValue [cells]
  (FieldValue/of FieldValue$Attribute/REPEATED (field-value-list cells)))

(deftest ^:parallel field-value-bytes-test
  (let [field-value-bytes @#'bigquery/field-value-bytes
        row-bytes         @#'bigquery/row-bytes]
    (testing "a cell's measured size grows with its actual string length, not its type"
      (is (< (field-value-bytes (prim-cell "x"))
             (field-value-bytes (prim-cell (apply str (repeat 1000 "x")))))))
    (testing "a null cell falls back to the per-cell overhead (no NPE)"
      (is (pos? (field-value-bytes (prim-cell nil)))))
    (testing "a REPEATED/RECORD cell sums its children, so it costs more than a scalar"
      (is (< (field-value-bytes (prim-cell "abc"))
             (field-value-bytes (repeated-cell [(prim-cell "abc") (prim-cell "abc") (prim-cell "abc")])))))
    (testing "row-bytes sums its cells"
      (is (= (+ (field-value-bytes (prim-cell "aa")) (field-value-bytes (prim-cell "bbb")))
             (row-bytes (field-value-list [(prim-cell "aa") (prim-cell "bbb")])))))))

(deftest ^:parallel next-page-size-test
  (let [next-size @#'bigquery/next-page-size]
    (testing "page size = budget / measured-avg-bytes-per-row"
      ;; 50 rows totalling 500 bytes -> avg 10 -> 1000/10 = 100
      (is (= 100 (next-size 1000 500 50 1000000))))
    (testing "heavier rows sample fewer rows per page"
      (is (< (next-size 1000 1000 10 1000000)    ; avg 100 -> 10 rows
             (next-size 1000 100 10 1000000))))  ; avg 10  -> 100 rows
    (testing "page size is at least 1, even when a single row exceeds the whole budget"
      (is (= 1 (next-size 100 10000 1 1000000))))
    (testing "page size never exceeds the remaining row budget"
      (is (= 5 (next-size 1000000000 10 10 5))))))

(defn- mock-page
  "A `TableResult` proxy exposing a page token and a fixed set of rows."
  ^TableResult [token rows]
  (proxy [TableResult] []
    (getNextPageToken [] token)
    (getValues [] rows)))

(deftest ^:parallel reducible-bigquery-results-nil-page-test
  (testing "a nil initial page reduces to an empty result instead of NPEing (#47339)"
    (is (= [] (into [] (#'bigquery/reducible-bigquery-results nil nil (constantly nil) (constantly nil)))))))

(deftest ^:synchronized adaptive-sample-next-page-test
  (let [requested (atom [])
        next-size  (fn [budget max-rows rows]
                     (reset! requested [])
                     (mt/with-dynamic-fn-redefs [bigquery/list-sample-page (fn [_bq size _token]
                                                                             (swap! requested conj size)
                                                                             (mock-page nil []))]
                       (binding [bigquery/*page-byte-budget* budget]
                         ((#'bigquery/adaptive-sample-next-page :table max-rows) (mock-page "tok" rows))
                         (first @requested))))
        light      (vec (repeatedly 5 #(field-value-list [(prim-cell "x")])))
        heavy      (vec (repeatedly 5 #(field-value-list [(prim-cell (apply str (repeat 5000 "x")))])))]
    (testing "the next page shrinks when the measured page is heavier (sliding window adapts to real data)"
      (is (< (next-size 100000 1000000 heavy)
             (next-size 100000 1000000 light))))
    (testing "the next page is clamped to the remaining row budget"
      (is (= 3 (next-size 1000000000 8 light))))
    (testing "no further page is fetched once the page token is blank"
      (is (nil? ((#'bigquery/adaptive-sample-next-page :table 100) (mock-page "" light)))))))

(defn- mock-query-page
  "Like [[mock-page]], but for the query-execution path: also exposes the schema and job-id that
  `bigquery-execute-response` reads off the first page."
  ^TableResult [token schema rows]
  (proxy [TableResult] []
    (getNextPageToken [] token)
    (getValues [] rows)
    (getSchema [] schema)
    (getJobId [] (JobId/of "test-project" "test-job"))))

(deftest ^:synchronized adaptive-query-paging-request-count-test
  (testing "10,000 rows × 250 cols: pages stay large and round trips stay few (#79273)"
    (let [n-rows    10000
          wide-row  (field-value-list (repeat 250 (prim-cell "0123456789")))
          schema    (Schema/of (u/varargs Field (for [i (range 250)]
                                                  (Field/of (str "c" i) LegacySQLTypeName/STRING no-fields))))
          ;; token is non-blank iff rows remain after this page
          page      (fn [remaining-after rows]
                      (mock-query-page (if (pos? remaining-after) "tok" "") schema rows))
          remaining (atom (- n-rows @#'bigquery/initial-page-rows))
          sizes     (atom [])
          requests  (atom 0)
          orig-next-page-size @#'bigquery/next-page-size]
      ;; `next-page-size` takes and returns primitive longs, so compiled callers invoke it through `IFn$LLLLL`.
      ;; The dynamic-redefs proxy is a plain variadic fn, and would throw ClassCastException there.
      #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
      (with-redefs [bigquery/next-page-size    (fn ^long [^long budget ^long bytes ^long rows ^long rem]
                                                 (let [n (long (orig-next-page-size budget bytes rows rem))]
                                                   (swap! sizes conj n)
                                                   n))
                    bigquery/query-results-page (fn [_job _opts]
                                                  (swap! requests inc)
                                                  (let [k    (min (long (peek @sizes)) @remaining)
                                                        rem  (swap! remaining - k)]
                                                    (page rem (vec (repeat k wide-row)))))]
        (let [{:keys [rows]}  (#'bigquery/bigquery-execute-response
                               (page (- n-rows 10) (vec (repeat 10 wide-row)))
                               nil nil
                               (fn [cols reducible] {:cols cols, :rows (into [] reducible)})
                               nil)
              expected-size   (quot (long @#'bigquery/*query-page-byte-budget*)
                                    (#'bigquery/row-bytes wide-row))
              expected-reqs   (long (Math/ceil (/ (- n-rows 10) (double expected-size))))]
          (is (= n-rows (count rows)))
          (is (every? #(= expected-size %) @sizes))
          (is (= expected-reqs @requests))
          (is (>= expected-size 1000)))))))

(deftest ^:synchronized later-page-fetch-failure-test
  (let [row        (field-value-list [(prim-cell "x")])
        schema     (Schema/of (u/varargs Field [(Field/of "c0" LegacySQLTypeName/STRING no-fields)]))
        ;; A non-blank token promises another page, so `adaptive-query-next-page` has to fetch one.
        first-page (mock-query-page "tok" schema [row])
        consume    #(#'bigquery/bigquery-execute-response
                     first-page nil nil
                     (fn [_cols reducible] (into [] reducible))
                     nil)]
    (testing "a later page that comes back nil is reported, not silently truncated (#47339)"
      (mt/with-dynamic-fn-redefs [bigquery/query-results-page (fn [_job _opts] nil)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"Cannot get next page from BigQuery"
                              (consume)))))
    (testing "a later page that throws surfaces the original error"
      (mt/with-dynamic-fn-redefs [bigquery/query-results-page (fn [_job _opts]
                                                                (throw (ex-info "onoes BigQuery failed to fetch a later page" {})))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"onoes BigQuery failed to fetch a later page"
                              (consume)))))))

;; These look like the macros from metabase.query-processor.expressions-test
;; but conform to bigquery naming rules
(defn- calculate-bird-scarcity* [formula filter-clause]
  (mt/formatted-rows
   [2.0]
   (mt/dataset daily-bird-counts
     (mt/run-mbql-query bird-count
       {:expressions {"bird_scarcity" formula}
        :fields      [[:expression "bird_scarcity"]]
        :filter      filter-clause
        :order-by    [[:asc $date]]
        :limit       10}))))

(defmacro ^:private calculate-bird-scarcity [formula & [filter-clause]]
  `(mt/dataset ~'daily-bird-counts
     (mt/$ids ~'bird-count
       (calculate-bird-scarcity* ~formula ~filter-clause))))

(deftest ^:parallel nulls-and-zeroes-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing (str "hey... expressions should work if they are just a Field! (Also, this lets us take a peek at the "
                  "raw values being used to calculate the formulas below, so we can tell at a glance if they're right "
                  "without referring to the EDN def)")
      (is (= [[nil] [0.0] [0.0] [10.0] [8.0] [5.0] [5.0] [nil] [0.0] [0.0]]
             (calculate-bird-scarcity $count))))))

(deftest ^:parallel nulls-and-zeroes-test-2
  (mt/test-driver :bigquery-cloud-sdk
    (testing (str "do expressions automatically handle division by zero? Should return `nil` in the results for places "
                  "where that was attempted")
      (is (= [[nil] [nil] [10.0] [12.5] [20.0] [20.0] [nil] [nil] [9.09] [7.14]]
             (calculate-bird-scarcity [:/ 100.0 $count]
                                      [:!= $count nil]))))))

(deftest ^:parallel nulls-and-zeroes-test-3
  (mt/test-driver :bigquery-cloud-sdk
    (testing (str "do expressions handle division by `nil`? Should return `nil` in the results for places where that "
                  "was attempted")
      (is (= [[nil] [10.0] [12.5] [20.0] [20.0] [nil] [9.09] [7.14] [12.5] [7.14]]
             (calculate-bird-scarcity [:/ 100.0 $count]
                                      [:or
                                       [:= $count nil]
                                       [:!= $count 0]]))))))

(deftest ^:parallel nulls-and-zeroes-test-4
  (mt/test-driver :bigquery-cloud-sdk
    (testing "can we handle BOTH NULLS AND ZEROES AT THE SAME TIME????"
      (is (= [[nil] [nil] [nil] [10.0] [12.5] [20.0] [20.0] [nil] [nil] [nil]]
             (calculate-bird-scarcity [:/ 100.0 $count]))))))

(deftest ^:parallel nulls-and-zeroes-test-5
  (mt/test-driver :bigquery-cloud-sdk
    (testing "ok, what if we use multiple args to divide, and more than one is zero?"
      (is (= [[nil] [nil] [nil] [1.0] [1.56] [4.0] [4.0] [nil] [nil] [nil]]
             (calculate-bird-scarcity [:/ 100.0 $count $count]))))))

(deftest ^:parallel nulls-and-zeroes-test-6
  (mt/test-driver :bigquery-cloud-sdk
    (testing "are nulls/zeroes still handled appropriately when nested inside other expressions?"
      (is (= [[nil] [nil] [nil] [20.0] [25.0] [40.0] [40.0] [nil] [nil] [nil]]
             (calculate-bird-scarcity [:* [:/ 100.0 $count] 2]))))))

(deftest ^:parallel nulls-and-zeroes-test-7
  (mt/test-driver :bigquery-cloud-sdk
    (testing (str "if a zero is present in the NUMERATOR we should return ZERO and not NULL "
                  "(`0 / 10 = 0`; `10 / 0 = NULL`, at least as far as MBQL is concerned)")
      (is (= [[nil] [0.0] [0.0] [1.0] [0.8] [0.5] [0.5] [nil] [0.0] [0.0]]
             (calculate-bird-scarcity [:/ $count 10]))))))

(deftest ^:parallel nulls-and-zeroes-test-8
  (mt/test-driver :bigquery-cloud-sdk
    (testing "can addition handle nulls & zeroes?"
      (is (= [[nil] [10.0] [10.0] [20.0] [18.0] [15.0] [15.0] [nil] [10.0] [10.0]]
             (calculate-bird-scarcity [:+ $count 10]))))))

(deftest ^:parallel nulls-and-zeroes-test-9
  (mt/test-driver :bigquery-cloud-sdk
    (testing "can subtraction handle nulls & zeroes?"
      (is (= [[nil] [10.0] [10.0] [0.0] [2.0] [5.0] [5.0] [nil] [10.0] [10.0]]
             (calculate-bird-scarcity [:- 10 $count]))))))

(deftest ^:parallel nulls-and-zeroes-test-10
  (mt/test-driver :bigquery-cloud-sdk
    (testing "can multiplications handle nulls & zeros?"
      (is (= [[nil] [0.0] [0.0] [10.0] [8.0] [5.0] [5.0] [nil] [0.0] [0.0]]
             (calculate-bird-scarcity [:* 1 $count]))))))

(deftest ^:parallel db-default-timezone-test
  (mt/test-driver :bigquery-cloud-sdk
    (is (= "UTC"
           (driver/db-default-timezone :bigquery-cloud-sdk (lib.metadata/database (mt/metadata-provider)))))))

(def ^:private numeric-val "-1.2E20")
(def ^:private decimal-val "2.3E16")
(def ^:private bignumeric-val "-7.5E30")
(def ^:private bigdecimal-val "5.2E35")

(defn- bigquery-project-id []
  (-> (tx/db-test-env-var-or-throw :bigquery-cloud-sdk :service-account-json)
      bigquery.common/service-account-json->service-account-credential
      (.getProjectId)))

(deftest reducible-describe-fields-test
  (mt/test-driver :bigquery-cloud-sdk
    (mt/with-temp [:model/Database db
                   {:engine  :bigquery-cloud-sdk
                    :details (-> (:details (mt/db))
                                 (assoc :project-id "bigquery-public-data"
                                        :dataset-filters-type "inclusion"
                                        :dataset-filters-patterns "bls_qcew"))}]
      (mt/with-db db
        ;; Each partition is one query. `bls_qcew` has ~120 tables, so 30 tables a partition gives a few queries.
        (let [orig-describe-dataset-fields-reducible @#'bigquery/describe-dataset-fields-reducible
              partition-size                         30]
          (testing "describe-fields queries tables on demand"
            (let [invocation-count (atom 0)]
              (with-redefs [bigquery/num-table-partitions partition-size
                            bigquery/describe-dataset-fields-reducible
                            (fn [& args]
                              (swap! invocation-count inc)
                              (apply orig-describe-dataset-fields-reducible args))]
                (is (not= [] (into [] (take 10) (driver/describe-fields :bigquery-cloud-sdk (lib.metadata/database (mt/metadata-provider))))))
                (is (= 1 @invocation-count)))))
          (testing "describe-fields correctly partitions tables for a reducible result"
            (let [invocation-count (atom 0)]
              (with-redefs [bigquery/num-table-partitions partition-size
                            bigquery/describe-dataset-fields-reducible
                            (fn [& args]
                              (swap! invocation-count inc)
                              (apply orig-describe-dataset-fields-reducible args))]
                (let [fields     (into [] (driver/describe-fields :bigquery-cloud-sdk (lib.metadata/database (mt/metadata-provider))))
                      num-tables (count (distinct (map :table-name fields)))]
                  (is (<= 22000 (count fields)))
                  (is (< partition-size num-tables)
                      "the dataset must have more tables than one partition holds")
                  (testing "one query for each partition of tables"
                    (is (= (long (Math/ceil (/ num-tables partition-size)))
                           @invocation-count))))))))))))

(deftest ^:parallel describe-fields-truncates-data-type-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "describe-fields truncates data_type in SQL: a STRUCT's data_type spells out its whole nested schema and
              the COLUMN_FIELD_PATHS join repeats it on every nested-leaf row, which OOMs sync on dynamic-key schemas"
      (let [captured-sql    (atom nil)
            captured-params (atom nil)]
        (binding [bigquery/*process-native* (fn [respond _database sql params _cancel-chan]
                                              (reset! captured-sql sql)
                                              (reset! captured-params params)
                                              (respond {:cols []} []))]
          (is (= [] (into [] (#'bigquery/describe-dataset-fields-reducible
                              :bigquery-cloud-sdk nil "some-project" "some_dataset" ["some_table"]))))
          (let [sql (-> @captured-sql u/lower-case-en (str/replace "`" ""))]
            (is (str/includes? sql "substr(c.data_type, ?, ?)"))
            (is (str/includes? sql "substr(p.data_type, ?, ?)"))
            ;; the "YES" between the pairs is the is_partitioning_column comparison
            (is (= [1 200 "YES" 1 200] (take 5 @captured-params)))))))))

(deftest ^:parallel describe-fields-reads-tables-one-by-one-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "describe-fields returns a table's fields before it reads the field paths of the tables after it, so a batch
              of tables with many nested STRUCT fields is never held in memory at once (#74413)"
      (let [nested-count   50
            rows-per-table (inc nested-count)
            struct-type    "STRUCT<entry_0 STRING>"
            rows           (for [table-name ["t0" "t1" "t2"]
                                 field-path (cons "items" (map #(str "items.entry_" %) (range nested-count)))]
                             [table-name "items" struct-type 1 false
                              (if (= field-path "items") struct-type "STRING") field-path nil])
            rows-read      (atom 0)]
        (binding [bigquery/*process-native* (fn [respond _database _sql _params _cancel-chan]
                                              (respond {:cols (mapv #(hash-map :name %)
                                                                    ["table_name" "column_name" "data_type"
                                                                     "ordinal_position" "partitioned"
                                                                     "nested_data_type" "field_path" "description"])}
                                                       (eduction (map #(do (swap! rows-read inc) %)) rows)))]
          (let [[field rows-read-by-first-field]
                (reduce (fn [_ field] (reduced [field @rows-read]))
                        nil
                        (#'bigquery/describe-dataset-fields-reducible
                         :bigquery-cloud-sdk nil "some-project" "some_dataset" ["t0" "t1" "t2"]))]
            (testing "the first field is the first table's STRUCT column with all its nested fields"
              (is (= ["t0" "items" "RECORD"] ((juxt :table-name :name :database-type) field)))
              (is (= nested-count (count (:nested-fields field)))))
            (testing "only the first table's rows, and the row that starts the next table, are read by then"
              (is (<= rows-read-by-first-field (inc rows-per-table))))))))))

(deftest ^:parallel describe-dataset-table-descriptions-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "a column's description comes from its own COLUMN_FIELD_PATHS entry, even when a row for one of its nested
              fields comes first (#18872)"
      (let [row             {:table_name "t" :column_name "r" :data_type "STRUCT<a STRING>" :ordinal_position 1}
            [record scalar] (#'bigquery/describe-dataset-table
                             "ds"
                             [(assoc row :nested_data_type "STRING" :field_path "r.a" :description "nested description")
                              (assoc row :nested_data_type "STRUCT<a STRING>" :field_path "r" :description "record description")
                              {:table_name       "t"
                               :column_name      "s"
                               :data_type        "STRING"
                               :ordinal_position 2
                               :nested_data_type "STRING"
                               :field_path       "s"
                               :description      nil}])]
        (is (= "record description" (:field-comment record)))
        (is (= ["nested description"] (map :field-comment (:nested-fields record))))
        (is (= "s" (:name scalar)))
        (is (not (contains? scalar :field-comment)))))))

(def ^:private native-dataset
  (tx/native-dataset-definition
   "native-dataset"
   [["categories"
     [{:field-name "name" :base-type :type/Text}]
     [["Asian"]
      ["Burger"]]]
    ["venues"
     [{:field-name "name" :base-type :type/Text}
      {:field-name "category_id" :base-type :type/Integer}]
     [["Red Medicine" 1]
      ["Stout Burgers & Beers" 2]
      ["The Apple Pan" 2]]]]
   [{:create-view [::sql.tx/table-identifier :category_view]
     :select [:venues.id [:venues.name :venue_name] [:categories.name :category_name]]
     :from [[[::sql.tx/table-identifier :venues] :venues]]
     :join [[[::sql.tx/table-identifier :categories] :categories] [:= :venues.category_id :categories.id]]
     :order-by [:venues.id]
     :limit [:inline 3]}
    {:create-table [::sql.tx/table-identifier :partition_by_range]
     :with-columns [[:customer_id :int64]]
     :raw ["PARTITION BY RANGE_BUCKET(customer_id, GENERATE_ARRAY(0,100,10)) "
           "OPTIONS (require_partition_filter = TRUE)"]}
    {:create-table [::sql.tx/table-identifier :partition_by_time]
     :with-columns [[:transaction_id :int64]
                    [:transaction_time :timestamp]]
     :raw ["PARTITION BY DATE(transaction_time) "
           "OPTIONS (require_partition_filter = TRUE)"]}
    {:create-table [::sql.tx/table-identifier :partition_by_ingestion_time]
     :with-columns [[:transaction_id :int64]]
     :raw ["PARTITION BY _PARTITIONDATE "
           "OPTIONS (require_partition_filter = TRUE)"]}
    {:create-table [::sql.tx/table-identifier :partition_by_ingestion_time_not_required]
     :with-columns [[:transaction_id :int64]]
     :raw ["PARTITION BY _PARTITIONDATE "
           "OPTIONS (require_partition_filter = FALSE)"]}
    {:create-table [::sql.tx/table-identifier :partition_by_range_not_required]
     :with-columns [[:customer_id :int64]
                    [:transaction_date :date]]
     :raw ["PARTITION BY RANGE_BUCKET(customer_id, GENERATE_ARRAY(0,100,10)) "
           "OPTIONS (require_partition_filter = false)"]}
    {:create-table [::sql.tx/table-identifier :not_partitioned]
     :with-columns [[:transaction_id :int64]]}
    {:insert-into [[::sql.tx/table-identifier :partition_by_range]]
     :values [[[:inline 1]] [[:inline 2]] [[:inline 3]]]}
    {:create-materialized-view [[::sql.tx/table-identifier :mv_partition_by_range]]
     :select [[[:+ :customer_id [:inline 41]] :vip_customer]]
     :from [[::sql.tx/table-identifier :partition_by_range]]
     :where [:= :customer_id [:inline 1]]}
    {:create-table [[::sql.tx/table-identifier :partition_by_datetime]]
     :with-columns [[:company :string]
                    [:founded :datetime]]
     :raw ["PARTITION BY DATE(founded) "
           "OPTIONS (require_partition_filter = TRUE)"]}
    {:insert-into [[::sql.tx/table-identifier :partition_by_datetime]]
     :columns [:company :founded]
     :values [[[:inline "Metabase"] [:raw "DATETIME('2014-10-10 00:00:00')"]]
              [[:inline "Tesla"] [:raw "DATETIME('2003-07-01 00:00:00')"]]
              [[:inline "Apple"] [:raw "DATETIME('1976-04-01 00:00:00')"]]]}
    {:create-materialized-view [[::sql.tx/table-identifier :mv_partition_by_datetime]]
     :select [[:company :ev_company]]
     :from [[::sql.tx/table-identifier :partition_by_datetime]]
     :where [:= :founded [:raw "DATETIME('2003-07-01 00:00:00')"]]}
    {:create-table [[::sql.tx/table-identifier :partition_by_time_2]]
     :with-columns [[:name :string]
                    [:birthday :timestamp]]
     :raw ["PARTITION BY DATE(birthday) "
           "OPTIONS (require_partition_filter = TRUE)"]}
    {:insert-into [[::sql.tx/table-identifier :partition_by_time_2]]
     :columns [:name :birthday]
     :values [[[:inline "Ngoc"] [:raw "TIMESTAMP('1998-04-17 00:00:00+00:00')"]]
              [[:inline "Quang"] [:raw "TIMESTAMP('1999-04-17 00:00:00+00:00')"]]
              [[:inline "Khuat"] [:raw "TIMESTAMP('1997-04-17 00:00:00+00:00')"]]]}
    {:create-table [[::sql.tx/table-identifier :partition_by_ingestion_time_2]]
     :with-columns [[:is_awesome :bool]]
     :raw ["PARTITION BY _PARTITIONDATE "
           "OPTIONS (require_partition_filter = TRUE)"]}
    {:insert-into [[::sql.tx/table-identifier :partition_by_ingestion_time_2]]
     :columns [:is_awesome]
     :values [[true] [false]]}
    {:create-table [[::sql.tx/table-identifier :partition_by_ingestion_time_not_required_2]]
     :with-columns [[:is_opensource :bool]]
     :raw ["PARTITION BY _PARTITIONDATE"]}
    {:insert-into [[::sql.tx/table-identifier :partition_by_ingestion_time_not_required_2]]
     :columns [:is_opensource]
     :values [[true] [false]]}
    {:create-table [::sql.tx/table-identifier :fv_partitioned_table]
     :with-columns [[:id :int64]
                    [:category :string]]
     :raw ["PARTITION BY _PARTITIONDATE "
           "OPTIONS (require_partition_filter = TRUE)"]}
    {:insert-into [::sql.tx/table-identifier :fv_partitioned_table]
     :columns [:id :category]
     :values [[[:inline 1] [:inline "coffee"]]
              [[:inline 2] [:inline "tea"]]
              [[:inline 3] [:inline "matcha"]]]}
    {:create-table [::sql.tx/table-identifier :cf_category]
     :with-columns [[:id :int64]
                    [:category :string [:raw ", PRIMARY KEY(id) NOT ENFORCED"]]]
     :raw ["PARTITION BY _PARTITIONDATE "
           "OPTIONS (require_partition_filter = TRUE)"]}
    {:insert-into [::sql.tx/table-identifier :cf_category]
     :columns [:id :category]
     :values [[[:inline 1] [:inline "coffee"]]
              [[:inline 2] [:inline "tea"]]]}
    {:create-table [::sql.tx/table-identifier :cf_product]
     :with-columns [[:id :int64]
                    [:category_id :int64]
                    [:name :string]]
     :raw ["PARTITION BY _PARTITIONDATE "
           "OPTIONS (require_partition_filter = TRUE)"]}
    {:alter-table [::sql.tx/table-identifier :cf_product]
     :add-constraint [:fk_product_category_id
                      :foreign-key [[:inline :category_id]]
                      :references [:inline [::sql.tx/table-identifier :cf_category]] [:composite :id]
                      [:raw "NOT ENFORCED"]]}
    {:insert-into [::sql.tx/table-identifier :cf_product]
     :columns [:id :category_id :name]
     :values [[[:inline 1] [:inline 1] [:inline "Americano"]]
              [[:inline 2] [:inline 1] [:inline "Cold brew"]]
              [[:inline 3] [:inline 2] [:inline "Herbal"]]
              [[:inline 4] [:inline 2] [:inline "Oolong"]]]}]))

(deftest sync-views-test
  (mt/test-driver
    :bigquery-cloud-sdk
    (mt/dataset
      native-dataset
      (let [view-name "category_view"]
        (is (contains? (into #{} (:tables (driver/describe-database :bigquery-cloud-sdk (lib.metadata/database (mt/metadata-provider)))))
                       {:schema (get-test-data-name) :name view-name :database_require_filter false})
            "`describe-database` should see the view")
        (is (= [{:name "id", :database-type "INTEGER" :base-type :type/Integer :database-position 0 :database-partitioned false :table-name view-name :table-schema (get-test-data-name)}
                {:name "venue_name", :database-type "STRING" :base-type :type/Text :database-position 1 :database-partitioned false :table-name view-name :table-schema (get-test-data-name)}
                {:name "category_name", :database-type "STRING" :base-type :type/Text :database-position 2 :database-partitioned false :table-name view-name :table-schema (get-test-data-name)}]
               (into [] (driver/describe-fields :bigquery-cloud-sdk (lib.metadata/database (mt/metadata-provider)) {:table-names [view-name], :schema-names [(get-test-data-name)]})))
            "`describe-fields` should see the fields in the view")
        (testing "describe-database"
          (qp.store/with-metadata-provider (mt/id)
            (is (= #{{:schema (get-test-data-name)
                      :name view-name
                      :database_require_filter false}}
                   (into #{}
                         (filter (comp #{view-name} :name))
                         (:tables (driver/describe-database :bigquery-cloud-sdk (lib.metadata/database (mt/metadata-provider)))))))))
        (testing "We should be able to run queries against the view (#3414)"
          (is (= [[1 "Red Medicine" "Asian"]
                  [2 "Stout Burgers & Beers" "Burger"]
                  [3 "The Apple Pan" "Burger"]]
                 (mt/rows
                  (mt/run-mbql-query nil
                    {:source-table (mt/id view-name)
                     :order-by     [[:asc (mt/id view-name :id)]]})))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                            Description sync (#18872)                                           |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private escaped-description
  "TABLE_OPTIONS stores table descriptions as GoogleSQL string literals: quotes and backslashes are escaped, control
  characters come out as `\\xHH` (not valid JSON), and non-ASCII is kept verbatim. Exercise all of those."
  "it's a \"quoted\" C:\\temp path,\ttab, new\nline, bell\u0007, 學生, 🚀")

(def ^:private descriptions-dataset
  "Dataset for the #18872 sync test: table-level, top-level column, RECORD column and nested subfield descriptions."
  (tx/map->DatabaseDefinition
   {:database-name "descriptions-dataset"
    :options       {}
    :table-definitions
    [(tx/map->TableDefinition
      {:table-name    "described_table"
       :table-comment "Top-level table description for sync test (#18872)."
       :rows          []
       :field-definitions
       [(tx/map->FieldDefinition
         {:field-name    "described_text"
          :base-type     :type/Text
          :field-comment "Top-level column description for sync test (#18872)."})
        (tx/map->FieldDefinition
         {:field-name "undescribed_text"
          :base-type  :type/Text})
        (tx/map->FieldDefinition
         {:field-name    "described_record"
          :base-type     :type/Dictionary
          :field-comment "Record column description for sync test (#18872)."
          :nested-fields [(tx/map->FieldDefinition
                           {:field-name    "described_nested"
                            :base-type     :type/Text
                            :field-comment "Nested column description for sync test (#18872)."})
                          (tx/map->FieldDefinition
                           {:field-name "undescribed_nested"
                            :base-type  :type/Text})]})]})
     (tx/map->TableDefinition
      {:table-name        "escaped_table"
       :table-comment     escaped-description
       :rows              []
       :field-definitions [(tx/map->FieldDefinition
                            {:field-name    "escaped_text"
                             :base-type     :type/Text
                             :field-comment escaped-description})]})]}))

(deftest sync-descriptions-test
  (testing "BigQuery driver propagates table and column descriptions during sync (#18872)"
    (mt/test-driver
      :bigquery-cloud-sdk
      (mt/dataset
        descriptions-dataset
        (testing "describe-database carries table-level descriptions"
          (let [descriptions (into {}
                                   (map (juxt :name :description))
                                   (:tables (driver/describe-database :bigquery-cloud-sdk (lib.metadata/database (mt/metadata-provider)))))]
            (is (= "Top-level table description for sync test (#18872)."
                   (descriptions "described_table")))
            (testing "including the escape sequences BigQuery writes into TABLE_OPTIONS"
              (is (= escaped-description (descriptions "escaped_table"))))))
        (testing "describe-fields carries column descriptions"
          (let [fields  (into [] (driver/describe-fields :bigquery-cloud-sdk (lib.metadata/database (mt/metadata-provider))
                                                         {:table-names  ["described_table" "escaped_table"]
                                                          :schema-names [(get-test-data-name)]}))
                by-name (into {} (map (juxt :name identity)) fields)]
            (is (= "Top-level column description for sync test (#18872)."
                   (:field-comment (by-name "described_text"))))
            (is (= escaped-description
                   (:field-comment (by-name "escaped_text"))))
            (testing "columns without a BigQuery description are emitted without :field-comment"
              (is (not (contains? (by-name "undescribed_text") :field-comment))))
            (testing "RECORD columns and their subfields carry their own descriptions"
              (let [record         (by-name "described_record")
                    nested-by-name (into {} (map (juxt :name identity)) (:nested-fields record))]
                (is (= "Record column description for sync test (#18872)."
                       (:field-comment record)))
                (is (= "Nested column description for sync test (#18872)."
                       (:field-comment (nested-by-name "described_nested"))))
                (is (not (contains? (nested-by-name "undescribed_nested") :field-comment)))))))
        (testing "sync writes the descriptions to the app DB"
          (is (= "Top-level table description for sync test (#18872)."
                 (t2/select-one-fn :description :model/Table :id (mt/id :described_table))))
          (is (= "Top-level column description for sync test (#18872)."
                 (t2/select-one-fn :description :model/Field :id (mt/id :described_table :described_text)))))))))

(deftest sync-materialized-view-test
  (mt/test-driver
    :bigquery-cloud-sdk
    (mt/dataset
      native-dataset
      (let [view-name "mv_partition_by_range"]
        (testing "describe-database"
          (qp.store/with-metadata-provider (mt/id)
            (is (= #{{:schema (get-test-data-name)
                      :name view-name
                      :database_require_filter false}}
                   (into #{}
                         (filter (comp #{view-name} :name))
                         (:tables (driver/describe-database :bigquery-cloud-sdk (lib.metadata/database (mt/metadata-provider)))))))))
        (testing "We should be able to run queries against the view (#3414)"
          (is (= [[42]]
                 (mt/rows
                  (mt/run-mbql-query nil
                    {:source-table (mt/id view-name)
                     :order-by     [[:asc (mt/id view-name :vip_customer)]]})))))))))

(mt/defdataset nested-records
  [["records"
    [{:field-name     "name"
      :base-type      :type/Text
      :effective-type :type/Text}
     {:field-name     "r"
      :base-type      :type/Dictionary
      :nested-fields  [{:field-name     "a"
                        :base-type      :type/Integer}
                       {:field-name     "b"
                        :base-type      :type/Text}
                       {:field-name     "rr"
                        :base-type      :type/Dictionary
                        :nested-fields  [{:field-name "aa"
                                          :base-type :type/Integer}]}]}]
    [["foo" {"a" 1 "b" "a" "rr" {"aa" 10}}]
     ["bar" {"a" 2 "b" "b"}]
     ["baz" {"a" 3 "b" "c"}]]]
   ["records_o"
    [{:field-name     "r"
      :base-type      :type/Dictionary
      :nested-fields  [{:field-name     "rr"
                        :base-type      :type/Integer}]}]
    [[{"rr" 1}]]]])

(deftest sync-nested-fields-test
  (mt/test-driver
    :bigquery-cloud-sdk
    (mt/dataset
      nested-records
      (let [database (driver/describe-database :bigquery-cloud-sdk (lib.metadata/database (mt/metadata-provider)))
            tables (sort-by :name (into [] (:tables database)))]
        (is (=? [{:name "records"} {:name "records_o"}] tables))
        (is (=? [{:name "id"}
                 {:name "name"}
                 {:name "r"
                  :database-type "RECORD",
                  :base-type :type/Dictionary,
                  :database-position 2
                  :nested-fields [{:name "a",
                                   :database-type "INTEGER",
                                   :base-type :type/Integer,
                                   :database-position 2,
                                   :nfc-path ["r"]}
                                  {:name "b",
                                   :database-type "STRING",
                                   :base-type :type/Text,
                                   :database-position 2,
                                   :nfc-path ["r"]}
                                  {:name "rr",
                                   :database-type "RECORD",
                                   :base-type :type/Dictionary,
                                   :database-position 2,
                                   :nfc-path ["r"],
                                   :nested-fields
                                   [{:name "aa",
                                     :database-type "INTEGER",
                                     :base-type :type/Integer,
                                     :database-position 2,
                                     :nfc-path ["r" "rr"]}]}]}]
                (-> (into [] (driver/describe-fields :bigquery-cloud-sdk (lib.metadata/database (mt/metadata-provider)) {:table-names ["records"]}))
                    (match/replace-all #'set? (sort-by :name &match)))))
        (is (=? [{:name "id"}
                 {:name "r"
                  :database-type "RECORD",
                  :base-type :type/Dictionary,
                  :nested-fields [{:name "rr",
                                   :database-type "INTEGER",
                                   :base-type :type/Integer,
                                   :nfc-path ["r"]}]}]
                (-> (into [] (filter (fn [x] (= (:table-name x) "records_o"))
                                     (driver/describe-fields :bigquery-cloud-sdk (lib.metadata/database (mt/metadata-provider)) {:table-names ["records" "records_o"]})))
                    (match/replace-all #'set? (sort-by :name &match)))))))))

(deftest ^:parallel query-nested-fields-test
  (mt/test-driver :bigquery-cloud-sdk
    (mt/dataset nested-records
      (let [query (mt/mbql-query records
                    {:fields [(mt/id :records :r :a)
                              (mt/id :records :r :b)
                              (mt/id :records :r :rr :aa)
                              (mt/id :records :r :rr)]})]
        (mt/with-native-query-testing-context query
          (is (= {:columns ["r.a" "r.b" "r.rr.aa" "r.rr"]
                  :rows    [[1 "a" 10 {:aa 10}] [2 "b" nil nil] [3 "c" nil nil]]}
                 (mt/rows+column-names (qp/process-query query)))))))))

(deftest sync-table-with-required-filter-test
  (mt/test-driver
    :bigquery-cloud-sdk
    (mt/dataset native-dataset
      (testing "tables that require a partition filters are synced correctly"
        (mt/with-model-cleanup [:model/Table]
          (let [table-name->is-filter-required? {"partition_by_range"              true
                                                 "partition_by_time"               true
                                                 "partition_by_ingestion_time"     true
                                                 "partition_by_range_not_required" false
                                                 "not_partitioned"                 false}]
            (testing "describe-database"
              (qp.store/with-metadata-provider (mt/id)
                (is (= #{{:schema (get-test-data-name)
                          :name "partition_by_ingestion_time",
                          :database_require_filter true}
                         {:schema (get-test-data-name), :name "partition_by_time", :database_require_filter true}
                         {:schema (get-test-data-name), :name "partition_by_range", :database_require_filter true}
                         {:schema (get-test-data-name),
                          :name "partition_by_range_not_required",
                          :database_require_filter false}
                         {:schema (get-test-data-name),
                          :name "partition_by_ingestion_time_not_required",
                          :database_require_filter false}}
                       (into #{}
                             (filter (comp #{"partition_by_range"
                                             "partition_by_time"
                                             "partition_by_ingestion_time"
                                             "partition_by_range_not_required"
                                             "partition_by_ingestion_time_not_required"} :name))
                             (:tables (driver/describe-database :bigquery-cloud-sdk (lib.metadata/database (mt/metadata-provider)))))))))
            (testing "tables that require a filter are correctly identified"
              (is (= table-name->is-filter-required?
                     (t2/select-fn->fn :name :database_require_filter :model/Table
                                       :name [:in (keys table-name->is-filter-required?)]))))
            (testing "partitioned fields are correctly identified"
              (is (= {["not_partitioned"                 "transaction_id"]   false
                      ["partition_by_range_not_required" "customer_id"]      true
                      ["partition_by_range_not_required" "transaction_date"] false
                      ["partition_by_range"              "customer_id"]      true
                      ["partition_by_ingestion_time"     "transaction_id"]   false
                      ["partition_by_ingestion_time"     "_PARTITIONTIME"]   true
                      ["partition_by_ingestion_time"     "_PARTITIONDATE"]   true
                      ["partition_by_time"               "transaction_time"] true
                      ["partition_by_time"               "transaction_id"]   false}
                     (->> (t2/query {:select [[:table.name :table_name] [:field.name :field_name] :field.database_partitioned]
                                     :from   [[:metabase_field :field]]
                                     :join   [[:metabase_table :table] [:= :field.table_id :table.id]]
                                     :where  [:and [:= :table.db_id (mt/id)]
                                              [:in :table.name (keys table-name->is-filter-required?)]]})
                          (map (fn [{:keys [table_name field_name database_partitioned]}]
                                 [[table_name field_name] database_partitioned]))
                          (into {})))))))))))

(deftest full-sync-partitioned-table-test
  (mt/test-driver
    :bigquery-cloud-sdk
    (mt/dataset native-dataset
      (testing "Partitioned tables that require a partition filter can be synced"
        (let [table-names   ["partition_by_range" "partition_by_time_2" "partition_by_datetime"
                             "partition_by_ingestion_time_2" "partition_by_ingestion_time_not_required_2"]
              mv-names      ["mv_partition_by_datetime" "mv_partition_by_range"]
              table-ids     (t2/select-pks-vec :model/Table :db_id (mt/id) :name [:in (concat mv-names table-names)])
              all-field-ids (t2/select-pks-vec :model/Field :table_id [:in table-ids])]
          (testing "Field values are correctly synced"
            ;; Manually activate Field values since they are not created during sync (#53387)
            (doseq [field (t2/select :model/Field :id [:in all-field-ids])]
              (field-values/get-or-create-full-field-values! field))
            (is (= {"customer_id"   #{1 2 3}
                    "vip_customer"  #{42}
                    "name"          #{"Khuat" "Quang" "Ngoc"}
                    "company"       #{"Metabase" "Tesla" "Apple"}
                    "ev_company"    #{"Tesla"}
                    "is_awesome"    #{true false}
                    "is_opensource" #{true false}}
                   (->> (t2/query {:select [[:field.name :field-name] [:fv.values :values]]
                                   :from   [[:metabase_field :field]]
                                   :join   [[:metabase_fieldvalues :fv] [:= :field.id :fv.field_id]]
                                   :where  [:and [:in :field.table_id table-ids]
                                            [:in :field.name ["customer_id" "vip_customer" "name" "is_awesome" "is_opensource" "company" "ev_company"]]]})
                        (map #(update % :values (comp set json/decode)))
                        (map (juxt :field-name :values))
                        (into {}))))))))))

(deftest full-sync-partitioned-table-test-2
  (mt/test-driver
    :bigquery-cloud-sdk
    (mt/dataset native-dataset
      (testing "Partitioned tables that require a partition filter can be synced"
        (testing "for ingestion time partitioned tables, we should sync the pseudocolumn _PARTITIONTIME and _PARTITIONDATE"
          (let [ingestion-time-partitioned-table-id (t2/select-one-pk :model/Table :db_id (mt/id)
                                                                      :name "partition_by_ingestion_time_not_required_2")]
            (is (=? [{:name           "_PARTITIONTIME"
                      :database_type "TIMESTAMP"
                      :base_type     :type/DateTimeWithLocalTZ
                      :database_position 1}
                     {:name           "_PARTITIONDATE"
                      :database_type "DATE"
                      :base_type     :type/Date
                      :database_position 2}]
                    (t2/select :model/Field :table_id ingestion-time-partitioned-table-id
                               :database_partitioned true {:order-by [[:name :desc]]}))))
          (testing "and query this table should return the column pseudocolumn as well"
            (is (malli=
                 [:tuple :boolean ms/TemporalString ms/TemporalString]
                 (first (mt/rows (mt/run-mbql-query partition_by_ingestion_time_not_required_2 {:limit 1})))))))))))

(deftest sync-update-require-partition-option-test
  (mt/test-driver :bigquery-cloud-sdk
    (mt/with-temp-test-data []
      (testing "changing the partition option should be updated during sync"
        (mt/with-model-cleanup [:model/Table]
          (let [table-name "partitioned_table"]
            (try
              (bigquery.tx/execute! (format "CREATE TABLE %s (customer_id INT64)
                                             PARTITION BY RANGE_BUCKET(customer_id, GENERATE_ARRAY(0, 100, 10));"
                                            (fmt-table-name "partitioned_table")))
              (testing "sanity check that it's not required at first"
                (sync/sync-database! (mt/id) {:scan :schema})
                (is (false? (t2/select-one-fn :database_require_filter :model/Table :name table-name))))
              (testing "sync should update require filter and set it to true"
                (bigquery.tx/execute! (format "ALTER TABLE IF EXISTS %s
                                               SET OPTIONS(require_partition_filter = true);"
                                              (fmt-table-name table-name)))
                (sync/sync-database! (mt/id) {:scan :schema})
                (is (true? (t2/select-one-fn :database_require_filter :model/Table :name table-name :db_id (mt/id)))))
              (finally
                (drop-table-if-exists! table-name)))))))))

(deftest ^:synchronized sync-fields-grouped-by-table!-on-partitioned-bigquery-table-test
  (testing "Partitioned BigQuery tables that require a partition filter can't go through
            run-distinct-batch directly (it bypasses the metadata-from-qp middleware that
            injects the partition filter). sync-fields-grouped-by-table! should detect this
            via can-batch-distinct? and fall back to the per-field path, which does go through
            the middleware. The distinct values must still come back correctly."
    (mt/test-driver :bigquery-cloud-sdk
      (mt/dataset native-dataset
        (let [category-field-id (u/auto-retry 1
                                  (try (mt/id :fv_partitioned_table :category)
                                       (catch Exception e
                                         (sync/sync-database! (mt/id) {:scan :schema})
                                         (throw e))))
              category-field    (t2/select-one :model/Field :id category-field-id)
              table             (t2/select-one :model/Table :id (:table_id category-field))]
          (testing "Dispatcher identifies this as a non-batch-able table"
            (is (false? (#'sync.field-values/can-batch-distinct? (lib.metadata/database (mt/metadata-provider)) table))))
          (testing "Distinct values come back correctly via the fallback per-field path"
            (t2/update! :model/Field :id category-field-id {:has_field_values :list})
            (t2/delete! :model/FieldValues :field_id category-field-id)
            (sync.field-values/sync-fields-grouped-by-table! [category-field])
            (is (= #{"coffee" "tea" "matcha"}
                   (set (:values (t2/select-one :model/FieldValues
                                                :field_id category-field-id
                                                :type :full)))))))))))

(deftest run-distinct-batch-project-id-override-test
  (testing "The batched field values query qualifies tables with the project-id of the database (#86111)"
    (mt/test-driver :bigquery-cloud-sdk
      (mt/with-temp [:model/Database {db-id :id} {:engine  :bigquery-cloud-sdk
                                                  :details {:project-id                  "data-project"
                                                            :project-id-from-credentials "creds-project"}}
                     :model/Table    table       {:db_id db-id :schema "my_dataset" :name "my_table"}
                     :model/Field    field       {:table_id (:id table) :name "category" :base_type :type/Text}]
        (let [captured-sql (atom nil)]
          (binding [bigquery/*process-native* (fn [_respond _database sql _params _cancel-chan]
                                                (reset! captured-sql sql)
                                                (throw (Exception. "Done.")))]
            (try
              (distinct-batch/run-distinct-batch :bigquery-cloud-sdk table [field])
              (catch Exception _)))
          (is (str/includes? (str @captured-sql) "`data-project.my_dataset.my_table`")))))))

(deftest search-field-from-table-requires-a-filter-test
  (testing "#40673"
    (mt/test-driver
      :bigquery-cloud-sdk
      (mt/dataset
        native-dataset
        (let [category-field-id (u/auto-retry
                                 1
                                  (try
                                    (mt/id :fv_partitioned_table :category)
                                    (catch Exception e
                                      (sync/sync-database! (mt/id) {:scan :schema})
                                      (throw e))))]
          (t2/update! :model/Field :id category-field-id {:has_field_values :search})
          (t2/delete! :model/FieldValues :field_id category-field-id)
          (= [["coffee"]]
             (mt/user-http-request :crowberto :get 200 (format "/field/%d/search/%d" category-field-id category-field-id)
                                   :value "co")))))))

(deftest chain-filter-with-fields-from-table-requires-a-filter-test
  (testing "#40673"
    (mt/test-driver
      :bigquery-cloud-sdk
      (mt/dataset
        native-dataset
        ;; Fake fk relationship for bigquery because apparently fk on bigquery is not a thing.
        ;; We want this to test whether chain filter add a filter on partitioned fields from joned tables.
        (t2/update! :model/Field :id (mt/id :cf_product :category_id) {:fk_target_field_id (mt/id :cf_category :id)})
        (mt/with-temp
          [:model/Card          card-category {:database_id   (mt/id)
                                               :table_id      (mt/id :cf_category)
                                               :dataset_query (mt/mbql-query cf_category)}
           :model/Card          card-product  {:database_id   (mt/id)
                                               :table_id      (mt/id :cf_product)
                                               :dataset_query (mt/mbql-query cf_product)}
           :model/Dashboard     dashboard     {:parameters [{:name "Category"
                                                             :slug "category"
                                                             :id   "_CATEGORY_"
                                                             :type :string/=}
                                                            {:name "Product Name"
                                                             :slug "Product name"
                                                             :id   "_NAME_"
                                                             :type :string/=}]}
           :model/DashboardCard _dashcard     {:card_id            (:id card-category)
                                               :dashboard_id       (:id dashboard)
                                               :parameter_mappings [{:parameter_id "_CATEGORY_"
                                                                     :card_id      (:id card-category)
                                                                     :target       [:dimension (mt/$ids $cf_category.category)]}]}
           :model/DashboardCard _dashcard     {:card_id            (:id card-product)
                                               :dashboard_id       (:id dashboard)
                                               :parameter_mappings [{:parameter_id "_NAME_"
                                                                     :card_id      (:id card-product)
                                                                     :target       [:dimension (mt/$ids $cf_product.name)]}]}]
          (testing "chained filter works"
            (is (= {:has_more_values false
                    :values          [["Americano"] ["Cold brew"]]}
                   (mt/user-http-request :crowberto :get 200 (format "/dashboard/%d/params/%s/values?%s=%s"
                                                                     (:id dashboard) "_NAME_" "_CATEGORY_" "coffee")))))
          (testing "getting values works"
            (is (= {:has_more_values false
                    :values          [["Americano"] ["Cold brew"] ["Herbal"] ["Oolong"]]}
                   (mt/user-http-request :crowberto :get 200 (format "/dashboard/%d/params/%s/values" (:id dashboard) "_NAME_")))))
          (testing "searching values works"
            (is (= {:has_more_values false
                    :values          [["Oolong"]]}
                   (mt/user-http-request :crowberto :get 200 (format "/dashboard/%d/params/%s/search/oo" (:id dashboard) "_NAME_"))))))))))

(deftest query-integer-pk-or-fk-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "We should be able to query a Table that has a :type/Integer column marked as a PK or FK"
      (let [mp (mt/metadata-provider)
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :users)))
                      (lib/order-by (lib.metadata/field mp (mt/id :users :id)) :asc)
                      (lib/limit 1))]
        (is (= [[1 "Plato Yeshua" "2014-04-01T08:30:00Z"]]
               (mt/rows (mt/user-http-request :rasta :post 202 "dataset" query))))))))

(deftest return-errors-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "If a Query fails, we should return the error right away (#14918)"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Error executing query"
           (qp/process-query
            {:database (mt/id)
             :type     :native
             :native   {:query "SELECT abc FROM 123;"}}))))))

(deftest synchronous-bigquery-exception-is-invalid-query-test
  (testing (str "BigQueryException thrown synchronously from .create (e.g. 'Too many query "
                "parameters') is wrapped with :type :invalid-query so the FE renders the "
                "actual error instead of 'We're experiencing server issues' (#71558)")
    ;; Simulate BigQuery rejecting the job at submission time (the synchronous .create path),
    ;; which is what happens when a query exceeds the 10000 parameter limit. Only `.create` is
    ;; called on the client before the throw, so the reify can stop there.
    (let [sync-error  (BigQueryException.
                       400
                       "Too many query parameters: 13444 exceeds limit of 10000.")
          mock-client (reify BigQuery
                        (^com.google.cloud.bigquery.Job create
                          [_
                           ^com.google.cloud.bigquery.JobInfo _job-info
                           ^"[Lcom.google.cloud.bigquery.BigQuery$JobOption;" _opts]
                          (throw sync-error)))]
      (mt/with-dynamic-fn-redefs [bigquery/database-details->client (constantly mock-client)]
        (let [ex (try
                   (#'bigquery/execute-bigquery (constantly nil) {} "SELECT 1" [] nil)
                   nil
                   (catch Throwable t t))]
          (is (some? ex)
              "expected execute-bigquery to throw")
          (is (instance? clojure.lang.ExceptionInfo ex)
              "execute-bigquery should wrap the raw BigQueryException in an ex-info")
          (is (= :invalid-query (some-> ex ex-data :type))
              "synchronous BigQueryException should be classified as :invalid-query")
          (is (re-find #"Too many query parameters" (ex-message ex))
              "the underlying BigQuery error message should be preserved"))))))

(deftest validate-query-length-test
  (let [limit @#'bigquery/max-sql-query-length-chars]
    (testing "at the limit, the query is allowed"
      (is (nil? (#'bigquery/validate-query-length! (str/join (repeat limit "x")) nil))))
    (testing "over the limit, it throws :invalid-query"
      (let [ex (try
                 (#'bigquery/validate-query-length! (str/join (repeat (inc limit) "x")) nil)
                 nil
                 (catch Throwable t t))]
        (is (= :invalid-query (some-> ex ex-data :type)))))))

(deftest project-id-override-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "Querying a different project-id works"
      (mt/with-temp [:model/Database
                     {db-id :id :as temp-db}
                     {:engine  :bigquery-cloud-sdk
                      :details (-> (:details (mt/db))
                                   (assoc :project-id "bigquery-public-data"
                                          :dataset-filters-type "inclusion"
                                          :dataset-filters-patterns "chicago_taxi_trips"))}]
        (mt/with-db temp-db
          (testing " for sync"
            (sync/sync-database! (:id temp-db) {:scan :schema})
            (let [[tbl & more-tbl] (t2/select :model/Table :db_id db-id)]
              (is (some? tbl))
              (is (nil? more-tbl))
              (is (= "taxi_trips" (:name tbl)))
              ;; make sure all the fields for taxi_tips were synced
              (is (= 23 (t2/count :model/Field :table_id (u/the-id tbl))))))
          (testing " for querying"
            (is (= 23
                   (count (mt/first-row
                           (mt/run-mbql-query taxi_trips
                             {:filter [:= [:field (mt/id :taxi_trips :payment_type) nil]
                                       "Cash"]
                              :limit  1}))))))
          (testing " for field values (#86111)"
            (let [field-id (mt/id :taxi_trips :payment_type)
                  table    (t2/select-one :model/Table :id (mt/id :taxi_trips))]
              (testing "uses the batched path"
                (is (true? (#'sync.field-values/can-batch-distinct? (lib.metadata/database (mt/metadata-provider)) table))))
              (t2/update! :model/Field :id field-id {:has_field_values :list})
              (t2/delete! :model/FieldValues :field_id field-id)
              (sync.field-values/sync-fields-grouped-by-table! [(t2/select-one :model/Field :id field-id)])
              (is (contains? (set (:values (t2/select-one :model/FieldValues :field_id field-id :type :full)))
                             "Cash"))))
          (testing " has project-id-from-credentials set correctly"
            (is (= (bigquery-project-id) (get-in temp-db [:details :project-id-from-credentials])))))))))

(deftest billing-project-override-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing (str ":billing-project-id sets the BigQuery client's default project "
                  "(which the SDK uses to route query jobs) #73271.")
      (let [captured (atom nil)
            orig-fn  (mt/original-fn #'bigquery/database-details->client)]
        (mt/with-dynamic-fn-redefs [bigquery/database-details->client
                                    (fn [details]
                                      (let [client (orig-fn details)]
                                        (reset! captured client)
                                        client))]
          (testing "unset -> client uses the SA's home project (from credentials)"
            (reset! captured nil)
            (driver/can-connect? :bigquery-cloud-sdk (:details (mt/db)))
            (is (= (bigquery-project-id)
                   (.getProjectId (.getOptions ^BigQuery @captured)))))
          (testing "set -> client uses the billing-project-id"
            (reset! captured nil)
            ;; The projectId is not validated at client-build time or by .listDatasets (which takes an
            ;; explicit projectId). We only need to trigger client construction and inspect it.
            (driver/can-connect? :bigquery-cloud-sdk
                                 (assoc (:details (mt/db))
                                        :billing-project-id "no-such-billing-project"))
            (is (= "no-such-billing-project"
                   (.getProjectId (.getOptions ^BigQuery @captured))))))
        (testing ":billing-project-id also fills in as data project when :project-id is unset"
          (let [details (dissoc (:details (mt/db)) :project-id)]
            (is (= "billing-doubles-as-data"
                   (bigquery.common/get-project-id
                    (assoc details :billing-project-id "billing-doubles-as-data")))
                "billing-project-id fills in when project-id is unset")
            (is (= "explicit-data"
                   (bigquery.common/get-project-id
                    (assoc details
                           :project-id "explicit-data"
                           :billing-project-id "different-billing")))
                ":project-id wins when both are set")
            (is (= (bigquery-project-id)
                   (bigquery.common/get-project-id details))
                "SA credentials' project when neither is set (regression)")))))))

(deftest bigquery-specific-types-test
  (testing "Table with decimal types"
    (mt/test-driver
      :bigquery-cloud-sdk
      (mt/with-temp-test-data []
        (mt/db)
        (let [tbl-nm (format "table_%s" (mt/random-name))]
          (bigquery.tx/execute!
           "CREATE TABLE `%s.%s`
             (numeric_col NUMERIC,
             decimal_col DECIMAL,
             bignumeric_col BIGNUMERIC,
             bigdecimal_col BIGDECIMAL,
             string255_col STRING(255),
             bytes32_col BYTES(32),
             numeric29_col NUMERIC(29),
             decimal29_col DECIMAL(29),
             bignumeric32_col BIGNUMERIC(32),
             bigdecimal76_col BIGDECIMAL(76,38))
             AS SELECT NUMERIC '%s', DECIMAL '%s', BIGNUMERIC '%s', BIGDECIMAL '%s', 'hello',
             B'mybytes', NUMERIC '%s', DECIMAL '%s', BIGNUMERIC '%s', BIGDECIMAL '%s'"
           (get-test-data-name)
           tbl-nm
           numeric-val
           decimal-val
           bignumeric-val
           bigdecimal-val
           numeric-val
           decimal-val
           bignumeric-val
           bigdecimal-val)
          (is (contains? (into #{} (:tables (driver/describe-database :bigquery-cloud-sdk (lib.metadata/database (mt/metadata-provider)))))
                         {:schema (get-test-data-name) :name tbl-nm :database_require_filter false})
              "`describe-database` should see the table")
          (is (= [{:base-type :type/Decimal
                   :table-name tbl-nm
                   :table-schema (get-test-data-name)
                   :database-partitioned false
                   :database-position 0
                   :database-type "NUMERIC"
                   :name "numeric_col"}
                  {:base-type :type/Decimal
                   :table-name tbl-nm
                   :table-schema (get-test-data-name)
                   :database-partitioned false
                   :database-position 1
                   :database-type "NUMERIC"
                   :name "decimal_col"}
                  {:base-type :type/Decimal
                   :table-name tbl-nm
                   :table-schema (get-test-data-name)
                   :database-partitioned false
                   :database-position 2
                   :database-type "BIGNUMERIC"
                   :name "bignumeric_col"}
                  {:base-type :type/Decimal
                   :table-name tbl-nm
                   :table-schema (get-test-data-name)
                   :database-partitioned false
                   :database-position 3
                   :database-type "BIGNUMERIC"
                   :name "bigdecimal_col"}
                  {:name "string255_col",
                   :table-name tbl-nm
                   :table-schema (get-test-data-name)
                   :database-type "STRING",
                   :base-type :type/Text,
                   :database-partitioned false,
                   :database-position 4}
                  {:name "bytes32_col",
                   :table-name tbl-nm,
                   :table-schema (get-test-data-name),
                   :database-type "BYTES",
                   :base-type :type/*,
                   :database-partitioned false,
                   :database-position 5}
                  {:name "numeric29_col",
                   :table-name tbl-nm,
                   :table-schema (get-test-data-name),
                   :database-type "NUMERIC",
                   :base-type :type/Decimal,
                   :database-partitioned false,
                   :database-position 6}
                  {:name "decimal29_col",
                   :table-name tbl-nm,
                   :table-schema (get-test-data-name),
                   :database-type "NUMERIC",
                   :base-type :type/Decimal,
                   :database-partitioned false,
                   :database-position 7}
                  {:name "bignumeric32_col",
                   :table-name tbl-nm
                   :table-schema (get-test-data-name)
                   :database-type "BIGNUMERIC",
                   :base-type :type/Decimal,
                   :database-partitioned false,
                   :database-position 8}
                  {:name "bigdecimal76_col",
                   :table-name tbl-nm
                   :table-schema (get-test-data-name)
                   :database-type "BIGNUMERIC",
                   :base-type :type/Decimal,
                   :database-partitioned false,
                   :database-position 9}]
                 (into [] (driver/describe-fields :bigquery-cloud-sdk (lib.metadata/database (mt/metadata-provider)) {:table-names [tbl-nm] :schema-names [(get-test-data-name)]})))
              "`describe-fields` should see the fields in the table")
          (sync/sync-database! (mt/id) {:scan :schema})
          (testing "We should be able to run queries against the table"
            (doseq [[col-nm param-v] {"numeric_col"    (bigdec numeric-val)
                                      "decimal_col"    (bigdec decimal-val)
                                      "bignumeric_col" (bigdec bignumeric-val)
                                      "bigdecimal_col" (bigdec bigdecimal-val)}]
              (testing (format "filtering against %s" col-nm)
                (is (= 1
                       (-> (mt/first-row
                            (mt/run-mbql-query nil
                              {:source-table (mt/id tbl-nm)
                               :aggregation  [[:count]]
                               :parameters   [{:name   col-nm
                                               :type   :number/=
                                               :target [:field (mt/id tbl-nm col-nm)]
                                               :value  [param-v]}]}))
                           first)))))))))))

(deftest sync-table-with-array-test
  (mt/test-driver
    :bigquery-cloud-sdk
    (testing "Tables with RECORD and ARRAY (REPEATED) columns can be synced successfully"
      (mt/with-temp-test-data []
        (let [tbl-nm (format "table_array_type_%s" (mt/random-name))]
          (doseq [sql [(format "CREATE TABLE `%s.%s` AS SELECT 1 AS int_col,
                                GENERATE_ARRAY(1,10) AS array_col,
                                STRUCT('Sam' AS name) AS primary,
                                [STRUCT('Rudisha' AS name)] AS participants"
                               (get-test-data-name)
                               tbl-nm)]]
            (bigquery.tx/execute! sql))
          (is (= [{:name "int_col" :database-type "INTEGER" :base-type :type/Integer :database-position 0 :database-partitioned false :table-name tbl-nm :table-schema (get-test-data-name)}
                  {:name "array_col" :database-type "ARRAY" :base-type :type/Array :database-position 1 :database-partitioned false :table-name tbl-nm :table-schema (get-test-data-name)}
                  {:name "primary",
                   :table-name tbl-nm
                   :table-schema (get-test-data-name)
                   :database-type "RECORD",
                   :base-type :type/Dictionary,
                   :database-partitioned false,
                   :database-position 2,
                   :nested-fields
                   #{{:name "name",
                      :table-name tbl-nm
                      :table-schema (get-test-data-name)
                      :database-type "STRING",
                      :base-type :type/Text,
                      :nfc-path ["primary"],
                      :database-position 2}}
                   :visibility-type :details-only}
                  {:name "participants",
                   :table-name tbl-nm
                   :table-schema (get-test-data-name)
                   :database-type "ARRAY",
                   :base-type :type/Array,
                   :database-partitioned false,
                   :database-position 3}]
                 (into [] (driver/describe-fields :bigquery-cloud-sdk (lib.metadata/database (mt/metadata-provider)) {:table-names [tbl-nm] :schema-names [(get-test-data-name)]})))
              "`describe-fields` should detect the correct base-type for array type columns"))))))

(deftest sync-inactivates-old-duplicate-tables
  (testing "If on the new driver, then downgrade, then upgrade again (#21981)"
    (mt/test-driver :bigquery-cloud-sdk
      (mt/dataset avian-singles
        (try
          (let [synced-tables (t2/select :model/Table :db_id (mt/id))]
            (is (= 2 (count synced-tables)))
            (t2/insert! :model/Table (map #(dissoc % :id :entity_id :schema) synced-tables))
            (sync/sync-database! (mt/id) {:scan :schema})
            (let [synced-tables (t2/select :model/Table :db_id (mt/id))]
              (is (partial= {true [{:name "messages"} {:name "users"}]
                             false [{:name "messages"} {:name "users"}]}
                            (-> (group-by :active synced-tables)
                                (update-vals #(sort-by :name %)))))))
          (finally (t2/delete! :model/Table :db_id (mt/id) :active false)))))))

(deftest retry-certain-exceptions-test
  (mt/test-driver :bigquery-cloud-sdk
    (let [fake-execute-called (atom false)
          orig-fn             (mt/original-fn #'bigquery/execute-bigquery)]
      (testing "Retry functionality works as expected"
        (mt/with-dynamic-fn-redefs [bigquery/execute-bigquery (fn [& args]
                                                                (if-not @fake-execute-called
                                                                  (do (reset! fake-execute-called true)
                                                                      ;; simulate a transient error being thrown
                                                                      (throw (ex-info "Transient error" {:retryable? true})))
                                                                  (apply orig-fn args)))]
          ;; run any other test that requires a successful query execution
          (table-rows-sample-test)
          ;; make sure that the fake exception was thrown, and thus the query execution was retried
          (is (true? @fake-execute-called)))))))

(deftest not-retry-cancellation-exception-test
  (mt/test-driver :bigquery-cloud-sdk
    (let [fake-execute-called (atom false)
          orig-fn        (mt/original-fn #'bigquery/execute-bigquery)]
      (testing "Should not retry query on cancellation"
        (mt/with-dynamic-fn-redefs [bigquery/execute-bigquery (fn [& args]
                                                                (if (not @fake-execute-called)
                                                                  (do (reset! fake-execute-called true)
                                                                      ;; Simulate a cancellation happening
                                                                      (throw (ex-info "Query cancelled" {::bigquery/cancelled? true})))
                                                                  (apply orig-fn args)))]
          (try
            (qp/process-query {:native {:query "SELECT CURRENT_TIMESTAMP() AS notRetryCancellationExceptionTest"} :database (mt/id)
                               :type     :native})
            ;; If no exception is thrown, then the test should fail
            (is false "Query should have failed")
            (catch clojure.lang.ExceptionInfo e
              ;; Verify exception as expected
              (is (= "Query cancelled" (.getMessage e)))
              ;; make sure that the fake exception was thrown
              (is (true? @fake-execute-called)))))))))

(deftest ^:parallel build-bigquery-request-maximum-bytes-billed-test
  (let [build-fn @#'bigquery/build-bigquery-request]
    (testing "maximum-bytes-billed is set when present in database details"
      (let [^QueryJobConfiguration request (build-fn "SELECT 1" [] {:maximum-bytes-billed "1099511627776"})]
        (is (= (Long/valueOf 1099511627776) (.getMaximumBytesBilled request)))))
    (testing "maximum-bytes-billed is not set when absent from database details"
      (let [^QueryJobConfiguration request (build-fn "SELECT 1" [] {})]
        (is (nil? (.getMaximumBytesBilled request)))))
    (testing "maximum-bytes-billed is not set when blank"
      (let [^QueryJobConfiguration request (build-fn "SELECT 1" [] {:maximum-bytes-billed ""})]
        (is (nil? (.getMaximumBytesBilled request)))))
    (testing "maximum-bytes-billed accepts numeric values (e.g. from API clients)"
      (let [^QueryJobConfiguration request (build-fn "SELECT 1" [] {:maximum-bytes-billed 1099511627776})]
        (is (= (Long/valueOf 1099511627776) (.getMaximumBytesBilled request)))))
    (testing "maximum-bytes-billed ignores non-numeric strings instead of throwing"
      (let [^QueryJobConfiguration request (build-fn "SELECT 1" [] {:maximum-bytes-billed "not-a-number"})]
        (is (nil? (.getMaximumBytesBilled request)))))))

(deftest maximum-bytes-billed-query-execution-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "queries against a database with maximum-bytes-billed set actually pass the limit to BigQuery"
      (testing "an unrealistically low limit causes BigQuery to reject the query"
        (mt/with-temp [:model/Database db {:engine  :bigquery-cloud-sdk
                                           :details (assoc (:details (mt/db))
                                                           :maximum-bytes-billed 1)}]
          (mt/with-db db
            (let [result (qp/process-query (mt/mbql-query venues {:limit 1}))]
              (is (= :failed (:status result)))
              (is (re-find #"(?i)would be billed|maximum.*bytes.*billed|exceeded"
                           (or (:error result) "")))))))
      (testing "a generous limit lets the query run"
        (mt/with-temp [:model/Database db {:engine  :bigquery-cloud-sdk
                                           :details (assoc (:details (mt/db))
                                                           :maximum-bytes-billed 1099511627776)}]
          (mt/with-db db
            (is (seq (mt/rows (mt/run-mbql-query venues {:limit 1}))))))))))

(defn- future-thread-names []
  ;; kinda hacky but we don't control this thread pool
  (into #{} (comp (map (fn [^Thread t] (.getName t)))
                  (filter #(str/includes? % "clojure-agent-send-off-pool")))
        (.keySet (Thread/getAllStackTraces))))

(deftest query-cancel-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "BigQuery queries can be canceled successfully"
      (mt/with-open-channels [canceled-chan (a/promise-chan)]
        (binding [bigquery/*page-size*     1000 ; set a relatively small pageSize
                  bigquery/*page-callback* (fn []
                                             (log/debug "*page-callback* called, sending cancel message")
                                             (a/>!! canceled-chan ::cancel))]
          (try
            ;; there's a race. Some data might be processed, and if so we get the partial result
            (mt/dataset test-data
              (let [query     (mt/query orders)
                    rows      (mt/rows
                               (binding [qp.pipeline/*canceled-chan* canceled-chan]
                                 (mt/process-query query)))
                    row-count (count rows)]
                (log/debugf "Loaded %d rows before BigQuery query was canceled" row-count)
                (testing "Somewhere between 0 and the size of the orders table rows were loaded before cancellation"
                  (is (< 0 row-count 10000)))))
            (catch clojure.lang.ExceptionInfo e
              (is (= "Query cancelled"
                     (ex-message e))))))))
    (testing "Cancel thread does not leak"
      (mt/dataset test-data
        (let [query        (assoc-in (mt/query orders) [:query :limit] 2)
              count-before (count (future-thread-names))]
          (dotimes [_ 10]
            (mt/process-query query))
          (let [count-after (count (future-thread-names))]
            (is (< count-after (+ count-before 5))
                "unbounded thread growth!")))))))

(deftest later-page-fetch-throws-test
  (mt/test-driver :bigquery-cloud-sdk
    ;; That the error surfaces at all is [[later-page-fetch-failure-test]]'s job, on mock pages. This one runs a real
    ;; query for what that harness cannot see: the threads `execute-bigquery` starts around the fetch.
    (testing "BigQuery query whose later page fetch throws leaks no threads"
      (let [count-before (count (future-thread-names))]
        ;; `query-results-page` serves only pages *after* the first -- `execute-bigquery` fetches the initial page
        ;; from `.getQueryResults` itself -- so its first call is already a later page.
        (mt/with-dynamic-fn-redefs [bigquery/query-results-page (fn [_job _options]
                                                                  (throw (ex-info "onoes BigQuery failed to fetch a later page" {})))]
          (dotimes [_ 10]
            (binding [bigquery/*page-size* 100] ; small first page so there is a second one
              (mt/dataset test-data
                (is (thrown-with-msg? Exception #"onoes BigQuery failed to fetch a later page"
                                      (mt/process-query (mt/query orders))))))))
        (testing "no thread leaks"
          (let [count-after (count (future-thread-names))]
            (is (< count-after (+ count-before 5)))))))))

(deftest cancel-page-test
  (mt/test-driver
    :bigquery-cloud-sdk
    (let [page-size 10
          max-rows 50000]
      (testing "Cancel happens after first page"
        (mt/with-open-channels [canceled-chan (a/promise-chan)]
          (binding [qp.pipeline/*canceled-chan* canceled-chan
                    bigquery/*page-size*     page-size
                    bigquery/*page-callback* (fn [] (a/put! canceled-chan true))]
            (mt/dataset test-data
              (is (thrown-with-msg?
                   Exception
                   #"Query cancelled"
                   (-> (mt/query orders {:query {:limit max-rows}})
                       mt/process-query))))))))))

(defn- synced-tables [db-attributes]
  (mt/with-temp [:model/Database db db-attributes]
    (sync/sync-database! (:id db) {:scan :schema})
    (t2/select :model/Table :db_id (u/the-id db))))

(deftest dataset-filtering-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "Filtering BigQuery connections for datasets works as expected"
      (mt/db) ;; force the creation of one test dataset
      (mt/dataset avian-singles
        (mt/db) ;; force the creation of another test dataset
        (let [;; This test is implemented in this way to avoid having to create new datasets, and to avoid
              ;; syncing most of the tables in the test DB.
              dataset-ids (#'bigquery/list-datasets (-> (mt/db)
                                                        :details
                                                        (dissoc :dataset-filters-type
                                                                :dataset-filters-patterns)))
              ;; get the first 4 characters of each dataset-id. The first 4 characters are used because the first 3 are
              ;; often used for bigquery dataset names e.g. `v4_test_data`
              prefixes (->> dataset-ids
                            (map (fn [dataset-id]
                                   (apply str (take 4 dataset-id)))))
              include-prefix (first prefixes)
              exclude-prefixes (rest prefixes)
              ;; inclusion-patterns selects the first dataset
              inclusion-patterns (str include-prefix "*")
              ;; exclusion-patterns excludes every dataset with exclude prefixes. It would exclude all other datasets
              ;; except ones that match the include-prefix, except there could be other tests creating new datasets for
              ;; the same test DB while this test is running, so we can't guarantee that the include-prefix will match all the
              ;; datasets
              exclusion-patterns (str/join "," (map #(str % "*") (set exclude-prefixes)))]
          (testing " with an inclusion filter"
            (let [tables (synced-tables {:name    "BigQuery Test DB with dataset inclusion filters"
                                         :engine  :bigquery-cloud-sdk
                                         :details (-> (mt/db)
                                                      :details
                                                      (assoc :dataset-filters-type "inclusion"
                                                             :dataset-filters-patterns inclusion-patterns))})]
              (is (seq tables))
              (doseq [{dataset-id :schema} tables]
                (is (str/starts-with? dataset-id include-prefix)))))
          (testing " with an exclusion filter"
            (let [tables (synced-tables {:name    "BigQuery Test DB with dataset inclusion filters"
                                         :engine  :bigquery-cloud-sdk
                                         :details (-> (mt/db)
                                                      :details
                                                      (assoc :dataset-filters-type "exclusion"
                                                             :dataset-filters-patterns exclusion-patterns))})]
              (testing "\ncheck that all synced tables do not start with any of the exclude prefixes"
                (doseq [{dataset-id :schema} tables]
                  (is (not (some #(str/starts-with? dataset-id %) exclude-prefixes)))))
              (testing "\ncheck that the dataset with the include prefix is not excluded"
                (is (some #(str/starts-with? (:schema %) include-prefix) tables))))))))))

(deftest normalize-away-dataset-id-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "Details should be normalized coming out of the DB, to switch hardcoded dataset-id to an inclusion filter"
      ;; chicken and egg problem; we need the temp DB ID in order to create temp tables, but the creation of this
      ;; temp DB will cause driver/normalize-db-details to fire
      (mt/with-temp [:model/Database db {:name    "Legacy BigQuery DB"
                                         :engine  :bigquery-cloud-sdk,
                                         :details {:dataset-id "my-dataset"
                                                   :service-account-json "{}"}}
                     :model/Table    table1 {:name "Table 1"
                                             :db_id (u/the-id db)}
                     :model/Table    table2 {:name "Table 2"
                                             :db_id (u/the-id db)}]
        (let [db-id      (u/the-id db)
              call-count (atom 0)
              orig-fn    (mt/original-fn #'bigquery/convert-dataset-id-to-filters!)]
          (mt/with-dynamic-fn-redefs [bigquery/convert-dataset-id-to-filters! (fn [database dataset-id]
                                                                                (swap! call-count inc)
                                                                                (orig-fn database dataset-id))]
            ;; fetch the Database from app DB a few more times to ensure the normalization changes are only called once
            (doseq [_ (range 5)]
              (is (nil? (get-in (t2/select-one :model/Database :id db-id) [:details :dataset-id]))))
            ;; the convert-dataset-id-to-filters! fn should have only been called *once* (as a result of the select
            ;; that runs at the end of creating the temp object, above ^
            ;; it should have persisted the change that removes the dataset-id to the app DB, so the next time someone
            ;; queries the domain object, they should see that as having already been done
            ;; hence, assert it was not called anymore here
            (is (= 0 @call-count) "convert-dataset-id-to-filters! should not have been called any more times"))
          ;; now, so we need to manually update the temp DB again here, to force the "old" structure
          (let [updated? (pos? (t2/update! :model/Database :id db-id {:details {:dataset-id "my-dataset"}}))]
            (is updated?)
            (let [updated (t2/select-one :model/Database :id db-id)]
              (is (nil? (get-in updated [:details :dataset-id])))
              ;; the hardcoded dataset-id connection property should have now been turned into an inclusion filter
              (is (= "my-dataset" (get-in updated [:details :dataset-filters-patterns])))
              (is (= "inclusion" (get-in updated [:details :dataset-filters-type])))
              ;; and the existing tables should have been updated with that schema
              (is (= ["my-dataset" "my-dataset"]
                     (t2/select-fn-vec :schema :model/Table :id [:in [(u/the-id table1) (u/the-id table2)]]))))))))))

(deftest query-drive-external-tables
  (mt/test-driver :bigquery-cloud-sdk
    (testing "Google Sheets external tables can be queried via BigQuery (#4179)"
      ;; link to the underlying Google sheet, which everyone in the Google domain should have edit permission on
      ;; https://docs.google.com/spreadsheets/d/1ETIY759w8Xd8ZXcL-IullMxWjKdO-sKSIUOfG1KYh8U/edit?usp=sharing
      ;; the service account to which our CI credentials are associated:
      ;;   metabase-ci@metabase-bigquery-ci.iam.gserviceaccount.com
      ;; was given View permission to this sheet (via the Drive UI), and was ALSO given BigQuery Data Viewer
      ;; permission in the BigQuery UI under the project (`metabase-bigquery-ci`), dataset (`google_drive_dataset`),
      ;; and table (`metabase_ci_bigquery_sheet`)
      (is (= [[1 "foo" "bar"]
              [2 "alice" "bob"]
              [3 "x" "y"]]
             (-> {:query
                  "SELECT * FROM `metabase-bigquery-ci.google_drive_dataset.metabase_ci_bigquery_sheet` ORDER BY `id`"}
                 mt/native-query
                 qp/process-query
                 mt/rows))))))

(deftest ^:parallel datetime-truncate-field-literal-form-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "Field literal forms should get datetime-truncated correctly (#20806)"
      (let [query (mt/mbql-query nil
                    {:source-query {:native (str/join
                                             \newline
                                             ["SELECT date"
                                              "FROM unnest(generate_date_array('2021-01-01', '2021-01-15')) date"])}
                     :breakout    [[:field "date" {:temporal-unit :week, :base-type :type/Date}]]
                     :aggregation [[:count]]})]
        (mt/with-native-query-testing-context query
          (is (= [["2020-12-27T00:00:00Z" 2]
                  ["2021-01-03T00:00:00Z" 7]
                  ["2021-01-10T00:00:00Z" 6]]
                 (mt/rows
                  (qp/process-query query)))))))))

(defn- pretty-sql-lines [sql]
  (str/split-lines (driver/prettify-native-form :bigquery-cloud-sdk sql)))

(deftest ^:parallel format-sql-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "native queries are compiled and formatted without whitespace errors (#30676)"
      (is (= (->> ["SELECT"
                   "  COUNT(*) AS `count`"
                   "FROM"
                   (format "  `%s.venues`" (get-test-data-name))]
                  ;; re-format the SQL in case formatting has changed once we have the correct test db name in place.
                  str/join
                  pretty-sql-lines)
             (->> (mt/mbql-query venues {:aggregation [:count]})
                  qp.compile/compile-with-inline-parameters
                  :query
                  pretty-sql-lines))))))

(deftest fingerprint-and-bin-bigdecimal-test
  (mt/test-driver
    :bigquery-cloud-sdk
    (mt/dataset
      (mt/dataset-definition
       "bigthings"
       [["bigthings"
         [{:field-name "bd" :base-type :type/Decimal}]
         [[12345678901234567890.1234567890M]
          [22345678901234567890.1234567890M]
          [32345678901234567890.1234567890M]]]])
      ;; Must sync field values
      (sync/sync-database! (mt/id))
      (is (= "BIGNUMERIC"
             (t2/select-one-fn :database_type :model/Field :id (mt/id :bigthings :bd))))
      (is (= [[12000000000000000000M 1]
              [21000000000000000000M 1]
              [30000000000000000000M 1]]
             (mt/rows
              (mt/run-mbql-query bigthings
                {:aggregation [[:count]]
                 :breakout [[:field %bigthings.bd
                             {:base-type :type/Decimal
                              :binning   {:strategy :default}}]]})))))))

(deftest bigquery-process-stop-test
  (mt/test-driver
    :bigquery-cloud-sdk
    (sync/sync-database! (mt/id) {:scan :schema})
    (let [before-names (future-thread-names)]
      (doseq [:let [callbacks (atom 0)]
              [stop-tag stopper] [[:exception #(throw (Exception. "My Exception"))]
                                  [:cancelled #(a/>!! qp.pipeline/*canceled-chan* true)]]
              [tag callback] [[:initial-query stopper]
                              [:during-page #(when (>= (swap! callbacks inc) 2)
                                               (stopper))]]]
        (testing (format "%s %s" tag stop-tag)
          (reset! callbacks 0)
          (binding [bigquery/*page-callback* callback
                    bigquery/*page-size* 10]
            (let [query  {:database (mt/id)
                          :type "native"
                          :native {:query (format "select * from `%s.orders` limit 100" (get-test-data-name))}}
                  expected-status (if (and (= :exception stop-tag) (= :initial-query tag)) 400 500)
                  result (mt/user-http-request :crowberto :post expected-status "dataset" query)]
              (is (= "failed" (:status result)))
              (is (= (if (= :cancelled stop-tag) "Query cancelled" "My Exception")
                     (:error result)))))))
      (is (< (count before-names) (+ (count (future-thread-names)) 5))))))

(deftest ^:parallel alternate-host-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "Alternate BigQuery host can be configured"
      (mt/with-temp [:model/Database {:as temp-db}
                     {:engine  :bigquery-cloud-sdk
                      :details (-> (:details (mt/db))
                                   (assoc :host "bigquery.example.com"))}]
        (let [^BigQuery client (#'bigquery/database-details->client (:details temp-db))]
          (is (= "bigquery.example.com"
                 (.getHost (.getOptions client)))
              "BigQuery client should be configured with alternate host"))))))

(deftest ^:parallel user-agent-is-set-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "User agent is set for bigquery requests"
      (let [^BigQuery client (#'bigquery/database-details->client (:details (mt/db)))
            mb-version       (:tag config/mb-version-info)
            run-mode         (name config/run-mode)
            user-agent       (format "Metabase/%s (GPN:Metabase; %s)" mb-version run-mode)]
        (is (= user-agent
               (-> client .getOptions .getUserAgent)))))))

(deftest ^:parallel read-timeout-is-configured-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "Read timeout is configured as the query-timeout-ms setting"
      (let [^BigQuery client (#'bigquery/database-details->client (:details (mt/db)))
            options (.getOptions client)
            ^HttpTransportOptions transport-options (.getTransportOptions options)]
        (is (= driver.settings/*query-timeout-ms*
               (.getReadTimeout transport-options)))))))

(deftest query-fails-after-read-timeout-ms-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "bigquery queries fail when they take longer than the read timeout"
      (binding [driver.settings/*query-timeout-ms* 1]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Invalid output: \[\"should be some, got: nil\"\]"
             (-> (mt/metadata-provider)
                 (lib/native-query "select 1")
                 (qp/process-query))))))))

(deftest ^:parallel timestamp-precision-test
  (mt/test-driver :bigquery-cloud-sdk
    (let [sql (str "select"
                   " timestamp '2024-12-11 16:23:55.123456 UTC' col_timestamp,"
                   " datetime  '2024-12-11T16:23:55.123456' col_datetime")
          query {:database (mt/id)
                 :type :native
                 :native {:query sql}}]
      (is (=? [["2024-12-11T16:23:55.123456Z" #"2024-12-11T16:23:55.123456.*"]]
              (-> (qp/process-query query)
                  mt/rows))))))

(deftest ^:parallel type->database-type-test
  (testing "type->database-type multimethod returns correct BigQuery types"
    (are [base-type expected] (= expected (driver/type->database-type :bigquery-cloud-sdk base-type))
      :type/Array              [[:raw "JSON"]]
      :type/Dictionary         [[:raw "JSON"]]
      :type/Boolean            [[:raw "BOOL"]]
      :type/Float              [[:raw "FLOAT64"]]
      :type/Integer            [[:raw "INT"]]
      :type/Number             [[:raw "INT"]]
      :type/Text               [[:raw "STRING"]]
      :type/TextLike           [[:raw "STRING"]]
      :type/Date               [[:raw "DATE"]]
      :type/DateTime           [[:raw "DATETIME"]]
      :type/DateTimeWithTZ     [[:raw "TIMESTAMP"]]
      :type/Time               [[:raw "TIME"]]
      :type/JSON               [[:raw "JSON"]]
      :type/SerializedJSON     [[:raw "JSON"]]
      :type/Decimal            [[:raw "BIGDECIMAL"]])))

(deftest ^:parallel compile-transform-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "compile-transform creates CREATE OR REPLACE TABLE"
      (is (= ["CREATE OR REPLACE TABLE `PRODUCTS_COPY` AS SELECT * FROM products" nil]
             (driver/compile-transform :bigquery-cloud-sdk {:query {:query "SELECT * FROM products"}
                                                            :output-table :PRODUCTS_COPY}))))
    (testing "compile-insert generates INSERT INTO"
      (is (= ["INSERT INTO `PRODUCTS_COPY` SELECT * FROM products" nil]
             (driver/compile-insert :bigquery-cloud-sdk {:query {:query "SELECT * FROM products"}
                                                         :output-table :PRODUCTS_COPY}))))))

(deftest ^:parallel ws-sa-description-roundtrip-test
  (testing "ws-sa-description and ws-sa-description->created-at are exact inverses"
    ;; This is a contract test. The SA description is the only place the
    ;; created-at marker is stored, so the writer in
    ;; `ws-create-service-account!` and the reader used by CI cleanup
    ;; (`metabase.test.data.bigquery-cloud-sdk/delete-old-isolation-service-accounts!`)
    ;; must agree on format. If this test fails, orphan SA cleanup will
    ;; silently break -- expired SAs will accumulate because their created-at
    ;; can no longer be parsed.
    (doseq [instant [(java.time.Instant/parse "2026-01-15T10:30:45.123456789Z")
                     (java.time.Instant/parse "2026-12-31T23:59:59Z")
                     (java.time.Instant/parse "2020-06-15T00:00:00Z")
                     (java.time.Instant/now)]]
      (is (= instant
             (bigquery.ws/ws-sa-description->created-at (bigquery.ws/ws-sa-description instant)))
          (str "round-trip failed for " instant))))
  (testing "ws-sa-description->created-at returns nil for non-conforming inputs"
    (is (nil? (bigquery.ws/ws-sa-description->created-at nil)))
    (is (nil? (bigquery.ws/ws-sa-description->created-at "")))
    (is (nil? (bigquery.ws/ws-sa-description->created-at "some other description")))
    (is (nil? (bigquery.ws/ws-sa-description->created-at "created-at:not-an-instant")))))

(deftest ^:parallel bigquery-field-filter-alias-test
  (mt/test-driver :bigquery-cloud-sdk
    (let [mp    (mt/metadata-provider)
          sql   (format "SELECT title as title, category AS category
                         FROM %s.products p
                         WHERE 1=1 [[ AND {{category}} ]]
                         ORDER BY p.title ASC;" (get-test-data-name))
          query (-> (lib/native-query mp sql)
                    (lib/with-template-tags {"category" {:name "category"
                                                         :alias "p.category"
                                                         :display-name "Category"
                                                         :type :dimension
                                                         :field-id (mt/id :products :category)
                                                         :widget-type :text}})
                    (assoc :parameters [{:type :text
                                         :target [:dimension [:template-tag "category"]]
                                         :value "Gadget"}]))]
      (is (= ["Aerodynamic Leather Computer" "Gadget"]
             (mt/first-row (qp/process-query query)))))))

(deftest ^:parallel clustering-clause-test
  (testing "clustering renders an inline CLUSTER BY with backtick-quoted columns, in order"
    (is (= "CLUSTER BY `category`, `price`"
           (#'bigquery/clustering-clause [{:kind :clustering :columns [{:name "category"} {:name "price"}]}]))))
  (testing "no clustering index -> no clause"
    (is (nil? (#'bigquery/clustering-clause [{:kind :btree :columns [{:name "category"}]}]))))
  (testing "a SQL-injection payload in a clustering column is backtick-escaped, so it can only ever be an identifier"
    (is (= "CLUSTER BY `c\\`; DROP TABLE x; --`"
           (#'bigquery/clustering-clause [{:kind :clustering :columns [{:name "c`; DROP TABLE x; --"}]}])))))

(deftest ^:parallel old-temp-dataset-names-test
  (testing "GC takes the dataset name from each `schema_name` row, and keeps only old temp datasets"
    (is (= ["temp_2023_02_01_00_82e897cb_ad31_4c82_a4b6_3e9e2e1dc1cb_test_data"]
           (#'bigquery.tx/old-temp-dataset-names
            4
            [["temp_2023_02_01_00_82e897cb_ad31_4c82_a4b6_3e9e2e1dc1cb_test_data"]
             ["temp_2050_02_01_00_82e897cb_ad31_4c82_a4b6_3e9e2e1dc1cb_test_data"]])))))
