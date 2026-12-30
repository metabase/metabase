(ns metabase.query-processor.streaming.csv-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.streaming.csv-test]}}}}}}
  (:require
   [clojure.data.csv :as csv]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.query-processor.streaming.interface :as qp.si]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.test.data.dataset-definitions :as defs]
   [metabase.util :as u])
  (:import
   (java.io BufferedOutputStream ByteArrayOutputStream)))

(set! *warn-on-reflection* true)

(defn- parse-and-sort-csv [response]
  (assert (some? response))
  (sort-by
   ;; ID in CSV is a string, parse it and sort it to get the first 5
   (comp #(Integer/parseInt %) first)
   ;; First row is the header
   (rest (csv/read-csv response))))

(defmethod driver/database-supports? [::driver/driver ::date-columns-should-be-emitted-without-time]
  [_driver _feature _database]
  true)

;; The following drivers are excluded from this test because their date types are acutally date times
(defmethod driver/database-supports? [:mongo ::date-columns-should-be-emitted-without-time]
  [_driver _feature _database]
  false)

(defmethod driver/database-supports? [:oracle ::date-columns-should-be-emitted-without-time]
  [_driver _feature _database]
  false)

(deftest ^:parallel ^:mb/driver-tests date-columns-should-be-emitted-without-time
  (mt/test-drivers (mt/normal-drivers-with-feature ::date-columns-should-be-emitted-without-time)
    (is (= [["1" "April 7, 2014"      "5" "12"]
            ["2" "September 18, 2014" "1" "31"]
            ["3" "September 15, 2014" "8" "56"]
            ["4" "March 11, 2014"     "5" "4"]
            ["5" "May 5, 2013"        "3" "49"]]
           (let [result (mt/user-http-request :crowberto :post 200 "dataset/csv"
                                              {:query       (mt/mbql-query checkins {:order-by [[:asc $id]], :limit 5})
                                               :format_rows true})]
             (take 5 (parse-and-sort-csv result)))))))

(deftest errors-not-include-visualization-settings
  (testing "Queries that error should not include visualization settings"
    ;; allowing `with-temp` here since it tests against the REST API
    #_{:clj-kondo/ignore [:discouraged-var]}
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query          (mt/mbql-query orders
                                                                        {:order-by [[:asc $id]], :limit 5})
                                              :visualization_settings {:column_settings {}
                                                                       :notvisiblekey   :notvisiblevalue}}]
      (mt/with-no-data-perms-for-all-users!
        (data-perms/set-database-permission! (perms-group/all-users)
                                             (mt/id)
                                             :perms/create-queries :query-builder)
        (let [results        (mt/user-http-request :rasta :post 200 (format "card/%d/query/csv" card-id))
              results-string (str results)
              illegal-strings ["notvisiblekey" "notvisiblevalue" "column_settings"
                               "visualization-settings" "viz-settings"]]
          (doseq [illegal illegal-strings]
            (is (false? (str/includes? results-string illegal)))))))))

(deftest check-an-empty-date-column
  (testing "NULL values should be written correctly"
    (mt/dataset defs/test-data-null-date
      (let [result (mt/user-http-request :crowberto :post 200 "dataset/csv"
                                         {:query        (mt/mbql-query checkins {:order-by [[:asc $id]], :limit 5})
                                          :format_rows true})]
        (is (= [["1" "April 7, 2014"      "" "5" "12"]
                ["2" "September 18, 2014" "" "1" "31"]
                ["3" "September 15, 2014" "" "8" "56"]
                ["4" "March 11, 2014"     "" "5" "4"]
                ["5" "May 5, 2013"        "" "3" "49"]]
               (parse-and-sort-csv result)))))))

(deftest ^:parallel ^:mb/driver-tests datetime-fields-are-untouched-when-exported
  (mt/test-drivers (mt/normal-drivers)
    (let [result (mt/user-http-request :crowberto :post 200 "dataset/csv"
                                       {:query       (mt/mbql-query users {:order-by [[:asc $id]], :limit 5})
                                        :format_rows true})]
      (is (= [["1" "Plato Yeshua" "April 1, 2014, 8:30 AM"]
              ["2" "Felipinho Asklepios" "December 5, 2014, 3:15 PM"]
              ["3" "Kaneonuskatew Eiran" "November 6, 2014, 4:15 PM"]
              ["4" "Simcha Yan" "January 1, 2014, 8:30 AM"]
              ["5" "Quentin Sören" "October 3, 2014, 5:30 PM"]]
             (parse-and-sort-csv result))))))

(deftest geographic-coordinates-test
  (testing "Ensure CSV longitude and latitude values are correctly exported"
    (let [result (mt/user-http-request
                  :rasta :post 200 "dataset/csv"
                  {:query {:database (mt/id)
                           :type     :query
                           :query    {:source-table (mt/id :venues)
                                      :fields       [[:field (mt/id :venues :id) {:base-type :type/Integer}]
                                                     [:field (mt/id :venues :longitude) {:base-type :type/Float}]
                                                     [:field (mt/id :venues :latitude) {:base-type :type/Float}]]
                                      :order-by     [[:asc (mt/id :venues :id)]]
                                      :limit        5}}
                   :format_rows true})]
      (is (= [["1" "165.37400000° W" "10.06460000° N"]
              ["2" "118.32900000° W" "34.09960000° N"]
              ["3" "118.42800000° W" "34.04060000° N"]
              ["4" "118.46500000° W" "33.99970000° N"]
              ["5" "118.26100000° W" "34.07780000° N"]]
             (parse-and-sort-csv result))))))

(defn- csv-export-with-cols
  "Given `ordered-cols` and a seq of result rows, write it as a CSV, then read the CSV back. Includes the header row."
  [ordered-cols rows]
  (driver/with-driver :h2
    (mt/with-metadata-provider (mt/id)
      (with-open [bos (ByteArrayOutputStream.)
                  os  (BufferedOutputStream. bos)]
        (let [results-writer (qp.si/streaming-results-writer :csv os)]
          (qp.si/begin! results-writer {:data {:ordered-cols ordered-cols}} {})
          (doall (map-indexed
                  (fn [i row] (qp.si/write-row! results-writer row i [] {}))
                  rows))
          (qp.si/finish! results-writer {:row_count (count rows)}))
        (let [bytea (.toByteArray bos)]
          (->> (csv/read-csv (u/strip-bom (String. bytea)))
               (map vec)))))))

(defn- csv-export
  "Given a seq of result rows, write it as a CSV, then read the CSV and return the resulting data."
  [rows]
  (rest (csv-export-with-cols [{:name "A", :display_name "A", :base_type :type/*}
                               {:name "B", :display_name "B", :base_type :type/*}
                               {:name "C", :display_name "C", :base_type :type/*}]
                              rows)))

(deftest csv-export-includes-utf8-bom-test
  (testing "CSV exports start with a UTF-8 BOM so Excel renders non-ASCII chars like £ correctly"
    (driver/with-driver :h2
      (mt/with-metadata-provider (mt/id)
        (with-open [bos (ByteArrayOutputStream.)
                    os  (BufferedOutputStream. bos)]
          (let [results-writer (qp.si/streaming-results-writer :csv os)]
            (qp.si/begin! results-writer {:data {:ordered-cols [{:name "A", :display_name "A", :base_type :type/*}]}} {})
            (qp.si/write-row! results-writer ["£37.65"] 0 [] {})
            (qp.si/finish! results-writer {:row_count 1}))
          (is (= [(unchecked-byte 0xEF) (unchecked-byte 0xBB) (unchecked-byte 0xBF)]
                 (take 3 (seq (.toByteArray bos))))))))))

(deftest csv-export-omits-utf8-bom-when-disabled-test
  (testing "CSV exports omit the UTF-8 BOM when `:csv-include-bom?` is false (#75875)"
    (driver/with-driver :h2
      (mt/with-metadata-provider (mt/id)
        (with-open [bos (ByteArrayOutputStream.)
                    os  (BufferedOutputStream. bos)]
          (let [results-writer (qp.si/streaming-results-writer :csv os)]
            (qp.si/begin! results-writer {:data {:ordered-cols [{:name "A", :display_name "A", :base_type :type/*}] :csv-include-bom? false}} {})
            (qp.si/write-row! results-writer ["£37.65"] 0 [] {})
            (qp.si/finish! results-writer {:row_count 1}))
          (let [bytes (seq (.toByteArray bos))]
            (is (not= [(unchecked-byte 0xEF) (unchecked-byte 0xBB) (unchecked-byte 0xBF)]
                      (take 3 bytes))
                "should not start with a BOM")
            ;; first byte should be the start of the (empty) header line, not the BOM
            (is (not= (unchecked-byte 0xEF) (first bytes)))))))))

(deftest csv-export-bom-respects-csv-include-bom-param-test
  (testing "the csv_include_bom API param controls whether the downloaded CSV starts with a UTF-8 BOM (#75875)"
    (let [bom-prefix? (fn [^String s] (str/starts-with? s u/utf8-bom))
          download    (fn [params]
                        (mt/user-http-request :crowberto :post 200 "dataset/csv"
                                              (merge {:query (mt/mbql-query venues {:order-by [[:asc $id]], :limit 1})}
                                                     params)))]
      (testing "omitted by default so external API consumers don't get an unexpected BOM"
        (is (false? (bom-prefix? (download {})))))
      (testing "included when explicitly true"
        (is (true? (bom-prefix? (download {:csv_include_bom true})))))
      (testing "omitted when false"
        (is (false? (bom-prefix? (download {:csv_include_bom false})))))
      (testing "the card query endpoint also honors the param"
        ;; allowing `with-temp` here since it tests against the REST API
        #_{:clj-kondo/ignore [:discouraged-var]}
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query venues {:order-by [[:asc $id]], :limit 1})}]
          (let [download-card (fn [params]
                                (mt/user-http-request :crowberto :post 200 (format "card/%d/query/csv" card-id) params))]
            (is (false? (bom-prefix? (download-card {}))))
            (is (true? (bom-prefix? (download-card {:csv_include_bom true}))))
            (is (false? (bom-prefix? (download-card {:csv_include_bom false}))))))))))

(deftest lazy-seq-realized-test
  (testing "Lazy seqs within rows are automatically realized during exports (#26261)"
    (let [row (first (csv-export [[(lazy-seq [1 2 3])]]))]
      (is (= ["[1 2 3]"] row))))
  (testing "LocalDate in a lazy seq (checking that elements in a lazy seq are formatted correctly as strings)"
    (let [row (first (csv-export [[(lazy-seq [#t "2021-03-30T"])]]))]
      (is (= ["[\"2021-03-30\"]"] row)))))

(deftest format-datetimes-test
  (testing "Format datetime columns the way we expect (#10803)"
    (let [query   (str "SELECT cast(parsedatetime('2020-06-03', 'yyyy-MM-dd') AS timestamp) AS \"birth_date\",\n"
                       "       cast(parsedatetime('2020-06-03 23:41:23', 'yyyy-MM-dd HH:mm:ss') AS timestamp) AS \"created_at\"")
          results (qp/process-query (assoc (mt/native-query {:query query}) :middleware {:format-rows? false}))]
      (is (= [["2020-06-03" "2020-06-03T23:41:23"]]
             (csv-export (mt/rows results)))))))

(deftest csv-field-separator-default-test
  (testing "Default comma separator works correctly"
    (let [rows   [["ID" "Name" "Value"]
                  ["1" "Test" "100"]
                  ["2" "Data" "200"]]
          result (csv-export rows)
          header (first result)]
      (is (= ["ID" "Name" "Value"] header)))))

(deftest csv-field-separator-semicolon-test
  (testing "Semicolon separator via HTTP API"
    (mt/with-temporary-setting-values [csv-field-separator ";"]
      (let [result (mt/user-http-request :crowberto :post 200 "dataset/csv"
                                         {:query       (mt/mbql-query venues {:order-by [[:asc $id]], :limit 2})
                                          :format_rows true})
            lines  (str/split-lines result)
            header (first lines)]
        (is (str/includes? header ";")
            "Header should use semicolon separator")
        (is (not (re-find #"(?<![\"\\]),(?![\"\\])" header))
            "Header should not contain unquoted commas as separators")))))

(deftest csv-field-separator-tab-test
  (testing "Tab separator via HTTP API"
    (mt/with-temporary-setting-values [csv-field-separator "\\t"]
      (let [result (mt/user-http-request :crowberto :post 200 "dataset/csv"
                                         {:query       (mt/mbql-query venues {:order-by [[:asc $id]], :limit 2})
                                          :format_rows true})
            lines  (str/split-lines result)
            header (first lines)]
        (is (str/includes? header "\t")
            "Header should use tab separator")))))

(deftest csv-separator-quoting-test
  (testing "Values containing the separator should be properly quoted"
    (mt/with-temporary-setting-values [csv-field-separator ";"]
      (let [result (mt/user-http-request
                    :crowberto :post 200 "dataset/csv"
                    {:query {:database (mt/id)
                             :type     :native
                             :native   {:query "SELECT 'Test' as name, 'Value;with;semicolons' as description"}}
                     :format_rows false})
            lines  (str/split-lines result)]
        (is (= 2 (count lines)) "Should have header and one data row")
        (is (str/includes? (second lines) "\"")
            "Value containing separator should be quoted")))))

(deftest formula-injection-test
  (testing "cell values that a spreadsheet would evaluate as a formula are neutralized (SEC-763)"
    (is (= [["'=1+1" "'@SUM(1+1)" "'+cmd|' /C calc'!A0"]
            ["'-cmd|' /C calc'!A0" "not a formula" "-1,234.56"]]
           (csv-export [["=1+1" "@SUM(1+1)" "+cmd|' /C calc'!A0"]
                        ["-cmd|' /C calc'!A0" "not a formula" "-1,234.56"]]))))
  (testing "column titles are neutralized too, since they can come from attacker-controlled table metadata"
    (let [result (csv-export-with-cols [{:name "=1+1" :display_name "=1+1" :base_type :type/Text}]
                                       [["ok"]])]
      (is (= ["'=1+1"] (first result))))))
