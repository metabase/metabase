(ns metabase.query-processor.streaming.xlsx-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [dk.ative.docjure.spreadsheet :as spreadsheet]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.query-processor.middleware.format-rows :as format-rows]
   [metabase.query-processor.streaming.common :as streaming.common]
   [metabase.query-processor.streaming.interface :as qp.si]
   [metabase.query-processor.streaming.xlsx :as qp.xlsx]
   [metabase.test :as mt]
   [metabase.util.json :as json])
  (:import
   (com.fasterxml.jackson.core JsonGenerator)
   (java.io
    BufferedInputStream
    BufferedOutputStream
    ByteArrayInputStream
    ByteArrayOutputStream)))

(set! *warn-on-reflection* true)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                     Format string generation unit tests                                        |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- format-string
  ([format-settings]
   (format-string format-settings nil))

  ([format-settings col]
   (let [viz-settings (streaming.common/viz-settings-for-col
                       (assoc col :field_ref [:field 1])
                       {:column_settings {(lib/field-id->column-settings-key 1) format-settings}})
         format-strings (@#'qp.xlsx/format-settings->format-strings viz-settings col true)]
     ;; If only one format string is returned (for datetimes) or both format strings
     ;; are equal, just return a single value to make tests more readable.
     (cond
       (= (count format-strings) 1)
       (first format-strings)

       (= (first format-strings) (second format-strings))
       (first format-strings)

       :else
       format-strings))))

(deftest format-settings->format-string-test
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Empty format settings don't produce a format string"
      (is (nil? (format-string {}))))))

(deftest format-settings->format-string-test-2
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "General number formatting"
      (testing "number-style (non-currency)"
        (is (= ["#,##0" "#,##0.##########"] (format-string {:number_style "decimal"})))
        (is (= ["#,##0" "#,##0.##########"]
               (format-string {:number_style "decimal", :currency_position "after"})))
        (is (= "#,##0.00%"   (format-string {:number_style "percent"})))
        (is (= "#,##0.00E+0" (format-string {:number_style "scientific"})))))))

(deftest format-settings->format-string-test-2b
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "General number formatting"
      (testing "Decimals"
        (is (= "#,##0"     (format-string {:decimals 0, :number_style "decimal"})))
        (is (= "#,##0%"    (format-string {:decimals 0, :number_style "percent"})))
        (is (= "#,##0E+0"  (format-string {:decimals 0, :number_style "scientific"})))
        (is (= "[$$]#,##0" (format-string {:decimals 0,
                                           :currency_in_header false,
                                           :number_style "currency"})))
        (is (= "#,##0.000"     (format-string {:decimals 3, :number_style "decimal"})))
        (is (= "#,##0.000%"    (format-string {:decimals 3, :number_style "percent"})))
        (is (= "#,##0.000E+0"  (format-string {:decimals 3, :number_style "scientific"})))
        (is (= "[$$]#,##0.000" (format-string {:decimals 3,
                                               :currency_in_header false,
                                               :number_style "currency"})))))))

(deftest format-settings->format-string-test-2b2
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "General number formatting"
      (testing "Decimals"
        (testing "Negative decimal values not supported (unlike on frontend); falls back to 0"
          (is (= "#,##0"     (format-string {:decimals -1, :number_style "decimal"})))
          (is (= "#,##0%"    (format-string {:decimals -1, :number_style "percent"})))
          (is (= "#,##0E+0"  (format-string {:decimals -1, :number_style "scientific"})))
          (is (= "[$$]#,##0" (format-string {:decimals           -1,
                                             :currency_in_header false,
                                             :number_style       "currency"}))))))))

(deftest format-settings->format-string-test-2b3
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "General number formatting"
      (testing "Decimals"
        (testing "Thousands separator can be omitted"
          (is (= ["###0" "###0.##########"]   (format-string {:number_separators "."}))))))))

(deftest format-settings->format-string-test-2b4
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "General number formatting"
      (testing "Decimals"
        (testing "Custom separators are not supported"
          (is (= ["#,##0" "#,##0.##########"] (format-string {:number_separators ", "})))
          (is (= ["#,##0" "#,##0.##########"] (format-string {:number_separators ".,"})))
          (is (= ["#,##0" "#,##0.##########"] (format-string {:number_separators ".’"}))))))))

(deftest format-settings->format-string-test-2c
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "General number formatting"
      (testing "Scale"
        ;; Scale should not affect format string since it is applied to the actual data prior to export
        (is (= ["#,##0" "#,##0.##########"]
               (format-string {:scale 2})))
        (is (= "#,##0.00"
               (format-string {:scale 2, :decimals 2})))))))

(deftest format-settings->format-string-test-2d
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "General number formatting"
      (testing "Prefix and suffix"
        (testing "Prefix/suffix on general number format"
          (is (= ["\"prefix\"#,##0"
                  "\"prefix\"#,##0.##########"]
                 (format-string {:prefix "prefix"})))
          (is (= ["#,##0\"suffix\""
                  "#,##0.##########\"suffix\""]
                 (format-string {:suffix "suffix"})))
          (is (= ["\"prefix\"#,##0\"suffix\""
                  "\"prefix\"#,##0.##########\"suffix\""]
                 (format-string {:prefix "prefix",
                                 :suffix "suffix"}))))))))

(deftest format-settings->format-string-test-2d2
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "General number formatting"
      (testing "Prefix and suffix"
        (testing "Prefix/suffix on number format w/fixed decimal count"
          (is (= "\"prefix\"#,##0.00"
                 (format-string {:decimals 2,
                                 :prefix   "prefix"})))
          (is (= "#,##0.00\"suffix\""
                 (format-string {:decimals 2,
                                 :suffix   "suffix"})))
          (is (= "\"prefix\"#,##0.00\"suffix\""
                 (format-string {:decimals 2,
                                 :prefix   "prefix",
                                 :suffix   "suffix"}))))))))

(deftest format-settings->format-string-test-2d3
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "General number formatting"
      (testing "Prefix and suffix"
        (testing "Prefix/suffix on percentage"
          (is (= "\"prefix\"#,##0.00%\"suffix\""
                 (format-string {:number_style "percent",
                                 :prefix       "prefix",
                                 :suffix       "suffix"}))))))))

(deftest format-settings->format-string-test-2d4
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "General number formatting"
      (testing "Prefix and suffix"
        (testing "Prefix/suffix on scientific notation"
          (is (= "\"prefix\"#,##0.00E+0\"suffix\""
                 (format-string {:number_style "scientific",
                                 :prefix       "prefix",
                                 :suffix       "suffix"}))))))))

(deftest format-settings->format-string-test-2d5
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "General number formatting"
      (testing "Prefix and suffix"
        (testing "Prefix/suffix on currency"
          (is (= "\"prefix\"[$$]#,##0.00\"suffix\""
                 (format-string {:currency_in_header false,
                                 :number_style       "currency",
                                 :prefix             "prefix",
                                 :suffix             "suffix"}))))))))

(deftest format-settings->format-string-test-3
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Currency formatting"
      (let [price-col {:semantic_type :type/Price, :effective_type :type/Float}]
        (testing "Default currency formatting is dollar sign"
          (is (= "[$$]#,##0.00" (format-string {:currency_in_header false} price-col))))))))

(deftest format-settings->format-string-currency-without-number-style-test
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Currency settings without an explicit number-style still produce a currency cell format (GDGT-2398)"
      ;; A column that has currency formatting (currency / currency-style / in-cell) but is NOT currency-semantic and
      ;; never had number-style "currency" persisted -- e.g. an aggregation, native, or model column that dropped its
      ;; :type/Currency semantic type. CSV emits "$" here, so XLSX must too.
      (let [non-currency-col {:base_type :type/Float, :effective_type :type/Float}]
        (is (= "[$$]#,##0.00"
               (format-string {:currency_in_header false
                               :currency_style     "symbol"
                               :currency           "USD"}
                              non-currency-col)))))))

(deftest format-settings->format-string-test-3b
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Currency formatting"
      (let [price-col {:semantic_type :type/Price, :effective_type :type/Float}]
        (testing "Uses native currency symbol if supported"
          (is (= "[$$]#,##0.00"   (format-string {:currency_in_header false, :currency "USD"} price-col)))
          (is (= "[$CA$]#,##0.00" (format-string {:currency_in_header false, :currency "CAD"} price-col)))
          (is (= "[$€]#,##0.00"   (format-string {:currency_in_header false, :currency "EUR"} price-col)))
          (is (= "[$¥]#,##0.00"   (format-string {:currency_in_header false, :currency "JPY"} price-col))))))))

(deftest format-settings->format-string-test-3c
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Currency formatting"
      (let [price-col {:semantic_type :type/Price, :effective_type :type/Float}]
        (testing "Falls back to code if native symbol not supported"
          (is (= "[$KGS] #,##0.00" (format-string {:currency_in_header false, :currency "KGS"} price-col)))
          (is (= "[$KGS] #,##0.00" (format-string {:currency_in_header false,
                                                   :currency "KGS",
                                                   :currency_style "symbol"}
                                                  price-col))))))))

(deftest format-settings->format-string-test-3d
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Currency formatting"
      (let [price-col {:semantic_type :type/Price, :effective_type :type/Float}]
        (testing "Respects currency-style option"
          (is (= "[$$]#,##0.00"            (format-string {:currency_in_header false,
                                                           :currency_style "symbol"}
                                                          price-col)))
          (is (= "[$USD] #,##0.00"         (format-string {:currency_in_header false,
                                                           :currency_style "code"}
                                                          price-col)))
          (is (= "#,##0.00\" US dollars\"" (format-string {:currency_in_header false,
                                                           :currency_style "name"}
                                                          price-col)))
          (is (= "[$€]#,##0.00"            (format-string {:currency_in_header false,
                                                           :currency "EUR",
                                                           :currency_style "symbol"}
                                                          price-col)))
          (is (= "[$EUR] #,##0.00"         (format-string {:currency_in_header false,
                                                           :currency "EUR",
                                                           :currency_style "code"}
                                                          price-col)))
          (is (= "#,##0.00\" euros\""      (format-string {:currency_in_header false,
                                                           :currency "EUR",
                                                           :currency_style "name"}
                                                          price-col))))))))

(deftest format-settings->format-string-test-3d2
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Currency formatting"
      (let [price-col {:semantic_type :type/Price, :effective_type :type/Float}]
        (testing "narrowSymbol uses symbol_native and produces correct format strings"
          (is (= "[$$]#,##0.00"   (format-string {:currency_in_header false,
                                                  :currency "USD",
                                                  :currency_style "narrowSymbol"}
                                                 price-col)))
          ;; CAD narrowSymbol is "$" (not "CA$" like symbol), so no space before number
          (is (= "[$$]#,##0.00"   (format-string {:currency_in_header false,
                                                  :currency "CAD",
                                                  :currency_style "narrowSymbol"}
                                                 price-col)))
          (is (= "[$€]#,##0.00"   (format-string {:currency_in_header false,
                                                  :currency "EUR",
                                                  :currency_style "narrowSymbol"}
                                                 price-col))))
        (testing "narrowSymbol falls back to code with space if symbol not supported"
          (is (= "[$KGS] #,##0.00" (format-string {:currency_in_header false,
                                                   :currency "KGS",
                                                   :currency_style "narrowSymbol"}
                                                  price-col))))))))

(deftest currency-position-format-string-test
  (mt/with-temporary-setting-values [custom-formatting {:type/Currency {:currency_position "after"}}]
    (let [price-col {:semantic_type :type/Price, :effective_type :type/Float}
          settings  {:currency "EUR", :currency_in_header false}]
      (testing "The instance default applies to all currency label styles"
        (doseq [[style expected] [["symbol" "#,##0.00\"\u00a0\"[$€]"]
                                  ["narrowSymbol" "#,##0.00\"\u00a0\"[$€]"]
                                  ["code" "#,##0.00\"\u00a0\"[$EUR]"]
                                  ["name" "#,##0.00\" euros\""]]]
          (is (= expected (format-string (assoc settings :currency_style style) price-col)))))
      (testing "Column settings override the instance default"
        (is (= "[$€]#,##0.00"
               (format-string (assoc settings :currency_position "before") price-col))))
      (testing "Currency names always follow the amount"
        (is (= "#,##0.00\" euros\""
               (format-string (assoc settings :currency_position "before"
                                     :currency_style "name") price-col))))
      (testing "Header currency labels stay out of the cell"
        (is (= "#,##0.00" (format-string (assoc settings :currency_in_header true) price-col)))))))

(deftest format-settings->format-string-test-3e
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Currency formatting"
      (testing "Currency not included for non-currency semantic types"
        (is (= "#,##0.00" (format-string {:currency_in_header false} {:semantic_type :type/Quantity})))))))

(deftest format-settings->format-string-test-3f
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Currency formatting"
      (let [price-col {:semantic_type :type/Price, :effective_type :type/Float}]
        (testing "Formatting options are ignored if currency-in-header is true or absent (defaults to true)"
          (is (= "#,##0.00" (format-string {:currency_style "symbol"} price-col)))
          (is (= "#,##0.00" (format-string {:currency_style "narrowSymbol"} price-col)))
          (is (= "#,##0.00" (format-string {:currency_style "name"} price-col)))
          (is (= "#,##0.00" (format-string {:currency_style "code"} price-col)))
          (is (= "#,##0.00" (format-string {:currency "USD"} price-col)))
          (is (= "#,##0.00" (format-string {:currency "EUR"} price-col)))
          (is (= "#,##0.00" (format-string {::currency-in-header true, :currency_style "symbol"} price-col)))
          (is (= "#,##0.00" (format-string {::currency-in-header true, :currency_style "narrowSymbol"} price-col)))
          (is (= "#,##0.00" (format-string {::currency-in-header true, :currency_style "name"} price-col)))
          (is (= "#,##0.00" (format-string {::currency-in-header true, :currency_style "code"} price-col)))
          (is (= "#,##0.00" (format-string {::currency-in-header true, :currency "USD"} price-col)))
          (is (= "#,##0.00" (format-string {::currency-in-header true, :currency "EUR"} price-col))))))))

(deftest format-settings->format-string-test-3g
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Currency formatting"
      (let [price-col {:semantic_type :type/Price, :effective_type :type/Float}]
        (testing "Global localization settings are incorporated with lower precedence than column format settings"
          (mt/with-temporary-setting-values [custom-formatting {:type/Currency {:currency "EUR",
                                                                                :currency_in_header false,
                                                                                :currency_style "code"}}]
            (is (= "[$EUR] #,##0.00" (format-string {} price-col)))
            (is (= "[$CAD] #,##0.00" (format-string {:currency "CAD"} price-col)))
            (is (= "[$€]#,##0.00"    (format-string {:currency_style "symbol"} price-col)))
            (is (= "#,##0.00"        (format-string {:currency_in_header true} price-col)))))))))

(deftest format-settings->format-string-test-4
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Datetime formatting"
      (let [date-col {:semantic_type :type/CreationTimestamp, :effective_type :type/Temporal}]
        (testing "date-style"
          (is (= "m/d/yyyy, h:mm am/pm"           (format-string {:date_style "M/D/YYYY"} date-col)))
          (is (= "d/m/yyyy, h:mm am/pm"           (format-string {:date_style "D/M/YYYY"} date-col)))
          (is (= "yyyy/m/d, h:mm am/pm"           (format-string {:date_style "YYYY/M/D"} date-col)))
          (is (= "mmmm d, yyyy, h:mm am/pm"       (format-string {:date_style "MMMM D, YYYY"} date-col)))
          (is (= "dmmmm, yyyy, h:mm am/pm"        (format-string {:date_style "DMMMM, YYYY"} date-col)))
          (is (= "dddd, mmmm d, yyyy, h:mm am/pm" (format-string {:date_style "dddd, MMMM D, YYYY"} date-col))))))))

(deftest format-settings->format-string-test-4b
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Datetime formatting"
      (let [date-col {:semantic_type :type/CreationTimestamp, :effective_type :type/Temporal}]
        (testing "date-style"
          (is (= "m/d/yyyy, h:mm am/pm"           (format-string {:date_style "M/D/YYYY"} date-col)))
          (is (= "d/m/yyyy, h:mm am/pm"           (format-string {:date_style "D/M/YYYY"} date-col)))
          (is (= "yyyy/m/d, h:mm am/pm"           (format-string {:date_style "YYYY/M/D"} date-col)))
          (is (= "mmmm d, yyyy, h:mm am/pm"       (format-string {:date_style "MMMM D, YYYY"} date-col)))
          (is (= "dmmmm, yyyy, h:mm am/pm"        (format-string {:date_style "DMMMM, YYYY"} date-col)))
          (is (= "dddd, mmmm d, yyyy, h:mm am/pm" (format-string {:date_style "dddd, MMMM D, YYYY"} date-col))))))))

(deftest format-settings->format-string-test-4c
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Datetime formatting"
      (let [date-col {:semantic_type :type/CreationTimestamp, :effective_type :type/Temporal}]
        (testing "date-separator"
          (is (= "m/d/yyyy, h:mm am/pm" (format-string {:date_style "M/D/YYYY", :date_separator "/"} date-col)))
          (is (= "m.d.yyyy, h:mm am/pm" (format-string {:date_style "M/D/YYYY", :date_separator "."} date-col)))
          (is (= "m-d-yyyy, h:mm am/pm" (format-string {:date_style "M/D/YYYY", :date_separator "-"} date-col))))))))

(deftest format-settings->format-string-test-4d
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Datetime formatting"
      (let [date-col {:semantic_type :type/CreationTimestamp, :effective_type :type/Temporal}]
        (testing "date-abbreviate"
          (is (= "mmm d, yyyy, h:mm am/pm"        (format-string {:date_abbreviate true} date-col)))
          (is (= "mmmm d, yyyy, h:mm am/pm"       (format-string {:date_abbreviate false} date-col)))
          (is (= "ddd, mmm d, yyyy, h:mm am/pm"   (format-string {:date_abbreviate true
                                                                  :date_style, "dddd, MMMM D, YYYY"} date-col)))
          (is (= "dddd, mmmm d, yyyy, h:mm am/pm" (format-string {:date_abbreviate false
                                                                  :date_style, "dddd, MMMM D, YYYY"} date-col))))))))

(deftest format-settings->format-string-test-4e
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Datetime formatting"
      (let [date-col {:semantic_type :type/CreationTimestamp, :effective_type :type/Temporal}]
        (testing "time-style"
          (is (= "mmmm d, yyyy, hh:mm"      (format-string {:time_style "HH:mm"} date-col)))
          (is (= "mmmm d, yyyy, hh:mm"      (format-string {:time_style "k:mm"} date-col)))
          (is (= "mmmm d, yyyy, h:mm am/pm" (format-string {:time_style "h:mm A"} date-col)))
          (is (= "mmmm d, yyyy, h am/pm"    (format-string {:time_style "h A"} date-col))))))))

(deftest format-settings->format-string-test-4f
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Datetime formatting"
      (let [date-col {:semantic_type :type/CreationTimestamp, :effective_type :type/Temporal}]
        (testing "time-enabled"
          (is (= "mmmm d, yyyy"                    (format-string {:time_enabled nil} date-col)))
          (is (= "mmmm d, yyyy, h:mm am/pm"        (format-string {:time_enabled "minutes"} date-col)))
          (is (= "mmmm d, yyyy, h:mm:ss am/pm"     (format-string {:time_enabled "seconds"} date-col)))
          (is (= "mmmm d, yyyy, h:mm:ss.000 am/pm" (format-string {:time_enabled "milliseconds"} date-col)))
          ;; time-enabled overrides time-styled
          (is (= "mmmm d, yyyy"                    (format-string {:time_style "h:mm A", :time_enabled nil} date-col))))))))

(deftest format-settings->format-string-test-4g
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Datetime formatting"
      (let [date-col {:semantic_type :type/CreationTimestamp, :effective_type :type/Temporal}]
        (testing ":unit values on temporal breakout fields"
          (let [month-col (assoc date-col :unit :month)
                year-col  (assoc date-col :unit :year)]
            (is (= "mmmm, yyyy" (format-string {} month-col)))
            (is (= "m/yyyy"     (format-string {:date_style "M/D/YYYY"} month-col)))
            (is (= "yyyy/m"     (format-string {:date_style "YYYY/M/D"} month-col)))
            (is (= "mmmm, yyyy" (format-string {:date_style "MMMM D, YYYY"} month-col)))
            (is (= "mmmm, yyyy" (format-string {:date_style "D MMMM, YYYY"} month-col)))
            (is (= "mmmm, yyyy" (format-string {:date_style "DDDD, MMMM D, YYYY"} month-col)))
            (is (= "yyyy"       (format-string {} year-col)))
            (is (= "yyyy"       (format-string {:date_style "M/D/YYYY"} year-col)))))))))

(deftest format-settings->format-string-test-4h
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Datetime formatting"
      (let [date-col {:semantic_type :type/CreationTimestamp, :effective_type :type/Temporal}]
        (testing "misc combinations"
          (is (= "yyyy.m.d, h:mm:ss am/pm"          (format-string {:date_style "YYYY/M/D",
                                                                    :date_separator ".",
                                                                    :time_style "h:mm A",
                                                                    :time_enabled "seconds"} date-col)))
          (is (= "dddd, mmmm d, yyyy, hh:mm:ss.000" (format-string {:date_style "dddd, MMMM D, YYYY",
                                                                    :time_style "HH:mm",
                                                                    :time_enabled "milliseconds"} date-col))))))))

(deftest format-settings->format-string-test-4i
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Datetime formatting"
      (let [date-col {:semantic_type :type/CreationTimestamp, :effective_type :type/Temporal}]
        (testing "Global localization settings are incorporated with lower precedence than column format settings"
          (mt/with-temporary-setting-values [custom-formatting {:type/Temporal {:date_style "YYYY/M/D",
                                                                                :date_separator ".",
                                                                                :time_style "HH:mm"}}]
            (is (= "yyyy.m.d, hh:mm"      (format-string {} date-col)))
            (is (= "d.m.yyyy, hh:mm"      (format-string {:date_style "D/M/YYYY"} date-col)))
            (is (= "yyyy-m-d, hh:mm"      (format-string {:date_separator "-"} date-col)))
            (is (= "yyyy.m.d, h:mm am/pm" (format-string {:time_style "h:mm A"} date-col)))))))))

(deftest format-settings->format-string-test-5
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "primary key and foreign key formatting"
      (is (= "0" (format-string {} {:semantic_type :type/PK})))
      (is (= "0" (format-string {} {:semantic_type :type/FK}))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                               XLSX export tests                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

;; These are tests that generate an XLSX binary and then parse and assert on its contents, to test logic and value
;; formatting that is specific to the XLSX format. These do NOT test any of the column ordering logic in
;; `metabase.query-processor.streaming`, or anything that happens in the API handlers for generating exports.

(defn parse-cell-content
  "Parses an XLSX sheet and returns the raw data in each row"
  [sheet]
  (mapv (fn [row]
          (mapv spreadsheet/read-cell row))
        (some-> sheet spreadsheet/into-seq)))

(defn parse-xlsx-results
  "Given a byte array representing an XLSX document, parses the query result sheet using the provided `parse-fn`"
  ([bytea]
   (parse-xlsx-results bytea parse-cell-content))

  ([bytea parse-fn]
   (with-open [is (BufferedInputStream. (ByteArrayInputStream. bytea))]
     (let [workbook (spreadsheet/load-workbook-from-stream is)
           sheet    (spreadsheet/select-sheet "Query result" workbook)]
       (parse-fn sheet)))))

(defn- xlsx-export
  [ordered-cols viz-settings rows & {:keys [parse-fn pivot-export-options format-rows?]}]
  (with-open [bos (ByteArrayOutputStream.)
              os  (BufferedOutputStream. bos)]
    (let [results-writer (qp.si/streaming-results-writer :xlsx os)]
      (qp.si/begin! results-writer {:data (cond-> {:ordered-cols ordered-cols
                                                   :pivot? (some? pivot-export-options)
                                                   :pivot-export-options pivot-export-options}
                                            (some? format-rows?) (assoc :format-rows? format-rows?))}
                    viz-settings)
      (doall (map-indexed
              (fn [i row] (qp.si/write-row! results-writer row i ordered-cols viz-settings))
              rows))
      (qp.si/finish! results-writer {:row_count (count rows)}))
    (let [bytea (.toByteArray bos)]
      (parse-xlsx-results bytea (or parse-fn parse-cell-content)))))

(defn- parse-format-strings
  [sheet]
  (for [^org.apache.poi.ss.usermodel.Row row (spreadsheet/into-seq sheet)]
    (map (fn [^org.apache.poi.xssf.usermodel.XSSFCell cell]
           (.. cell getCellStyle getDataFormatString))
         row)))

(deftest export-format-test
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "Different format strings are used for ints and numbers that round to ints (with 2 decimal places)"
      (is (= [["#,##0"] ["#,##0.##########"] ["#,##0"] ["#,##0.##########"] ["#,##0"] ["#,##0.##########"]]
             (rest (xlsx-export [{:field_ref [:field 1] :name "Col" :semantic_type :type/Cost}]
                                {}
                                [[1] [1.23] [1.004] [1.005] [10000000000] [10000000000.123]]
                                :parse-fn parse-format-strings)))))
    (testing "Misc format strings are included correctly in exports"
      (is (= ["[$€]#,##0.00"]
             (second (xlsx-export [{:field_ref [:field 1] :name "Col" :semantic_type :type/Cost}]
                                  {:column_settings {(lib/field-id->column-settings-key 1)
                                                     {:currency           "EUR"
                                                      :currency_in_header false}}}
                                  [[1.23]]
                                  :parse-fn parse-format-strings))))
      (is (= ["yyyy.m.d, h:mm:ss am/pm"]
             (second (xlsx-export [{:field_ref [:field 1] :name "Col" :effective_type :type/Temporal}]
                                  {:column_settings {(lib/field-id->column-settings-key 1)
                                                     {:date_style     "YYYY/M/D",
                                                      :date_separator ".",
                                                      :time_style     "h:mm A",
                                                      :time_enabled   "seconds"}}}
                                  [[#t "2020-03-28T10:12:06.681"]]
                                  :parse-fn parse-format-strings)))))))

(deftest ^:parallel column-order-test
  (testing "Column titles are ordered correctly in the output"
    (is (= ["Col1" "Col2"]
           (first (xlsx-export [{:id 0, :name "Col1"} {:id 1, :name "Col2"}] {} []))))
    (is (= ["Col2" "Col1"]
           (first (xlsx-export [{:id 0, :name "Col2"} {:id 1, :name "Col1"}] {} [])))))
  (testing "Data in each row is reordered by output-order prior to export"
    (is (= [["b" "a"] ["d" "c"]]
           (rest (xlsx-export [{:id 0, :name "Col1"} {:id 1, :name "Col2"}]
                              {:output-order [1 0]}
                              [["a" "b"] ["c" "d"]])))))
  (testing "Rows not included by index in output-order are excluded from export"
    (is (= [["b"] ["d"]]
           (rest (xlsx-export [{:id 0, :name "Col1"} {:id 1, :name "Col2"}]
                              {:output-order [1]}
                              [["a" "b"] ["c" "d"]]))))))

(deftest ^:parallel column-title-test
  (testing ":column_title precedence over :display_name, which takes precendence over :name"
    (is (= ["Display name"]
           (first (xlsx-export [{:id 0, :display_name "Display name", :name "Name"}] {} []))))
    (is (= ["Column title"]
           (first (xlsx-export [{:id 1, :display_name "Display name", :name "Name" :field_ref [:field 1]}]
                               {:column_settings {(lib/field-id->column-settings-key 1) {:column_title "Column title"}}}
                               []))))
    ;; Columns can be correlated to viz settings by :name if :id is missing (e.g. for native queries)
    (is (= ["Column title"]
           (first (xlsx-export [{:display_name "Display name", :name "Name"}]
                               {:column_settings {(lib/column-name->column-settings-key "Name") {:column_title "Column title"}}}
                               []))))))

(deftest ^:parallel column-title-test-2
  (testing "Currency is included in column title if necessary"
    ;; Dollar symbol is included by default if semantic type of column derives from :type/Currency
    (is (= ["Col ($)"]
           (first (xlsx-export [{:id 1, :name "Col", :semantic_type :type/Cost}]
                               {:column_settings {(lib/field-id->column-settings-key 1) {}}}
                               []))))
    ;; Currency code is used if requested in viz settings
    (is (= ["Col (USD)"]
           (first (xlsx-export [{:id 1, :name "Col", :semantic_type :type/Cost :field_ref [:field 1]}]
                               {:column_settings {(lib/field-id->column-settings-key 1)
                                                  {:currency "USD",
                                                   :currency_style "code"}}}
                               []))))
    ;; Currency name is used if requested in viz settings
    (is (= ["Col (US dollars)"]
           (first (xlsx-export [{:id 1, :name "Col", :semantic_type :type/Cost :field_ref [:field 1]}]
                               {:column_settings {(lib/field-id->column-settings-key 1)
                                                  {:currency "USD",
                                                   :currency_style "name"}}}
                               []))))
    ;; Currency type from viz settings is respected
    (is (= ["Col (€)"]
           (first (xlsx-export [{:id 1, :name "Col", :semantic_type :type/Cost :field_ref [:field 1]}]
                               {:column_settings {(lib/field-id->column-settings-key 1) {:currency "EUR"}}}
                               []))))
    ;; narrowSymbol uses symbol_native (e.g. "$" for CAD instead of "CA$")
    (is (= ["Col ($)"]
           (first (xlsx-export [{:id 1, :name "Col", :semantic_type :type/Cost :field_ref [:field 1]}]
                               {:column_settings {(lib/field-id->column-settings-key 1)
                                                  {:currency "CAD",
                                                   :currency_style "narrowSymbol"}}}
                               []))))
    ;; narrowSymbol falls back to code if symbol not supported
    (is (= ["Col (KGS)"]
           (first (xlsx-export [{:id 1, :name "Col", :semantic_type :type/Cost :field_ref [:field 1]}]
                               {:column_settings {(lib/field-id->column-settings-key 1)
                                                  {:currency "KGS", :currency_style "narrowSymbol"}}}
                               []))))
    ;; Falls back to code if native symbol is not supported
    (is (= ["Col (KGS)"]
           (first (xlsx-export [{:id 1, :name "Col", :semantic_type :type/Cost :field_ref [:field 1]}]
                               {:column_settings {(lib/field-id->column-settings-key 1)
                                                  {:currency "KGS", :currency_style "symbol"}}}
                               []))))
    ;; Currency not included unless semantic type of column derives from :type/Currency
    (is (= ["Col"]
           (first (xlsx-export [{:id 1, :name "Col"}]
                               {:column_settings {(lib/field-id->column-settings-key 1) {:currency "USD"}}}
                               []))))
    ;; Currency not included if :currency_in_header is false
    (is (= ["Col"]
           (first (xlsx-export [{:id 1, :name "Col", :semantic_type :type/Cost :field_ref [:field 1]}]
                               {:column_settings {(lib/field-id->column-settings-key 1)
                                                  {:currency "USD",
                                                   :currency_style "code",
                                                   :currency_in_header false}}}
                               []))))))

(deftest ^:parallel column-title-test-3
  (testing "If a col is remapped to a foreign key field, the title is taken from the viz settings for its fk_field_id (#18573)"
    (is (= ["Correct title"]
           (first (xlsx-export [{:id 2, :fk_field_id 1, :remapped_from "FIELD_1" :field_ref [:field 2]}]
                               {:column_settings {(lib/field-id->column-settings-key 2) {:column_title "Incorrect title"}
                                                  (lib/field-id->column-settings-key 1) {:column_title "Correct title"}}}
                               []))))))

(deftest duration-format-string-test
  (mt/with-temporary-setting-values [custom-formatting {}]
    (are [settings expected] (= expected (format-string (assoc settings :number_style "duration")))
      {}                                                      "[h]:mm:ss"
      {:duration_precision "minute"}                 "[h]:mm"
      {:duration_precision "millisecond"}            "[h]:mm:ss.000"
      {:duration_style "narrow"}                      "[h]\"h \"m\"m \"s\"s\""
      {:duration_style     "narrow"
       :duration_precision "minute"}                 "[h]\"h \"m\"m\""
      {:duration_style     "narrow"
       :duration_precision "millisecond"}            "[h]\"h \"m\"m \"s.000\"s\""
      {:prefix "~" :suffix " total"}          "\"~\"[h]:mm:ss\" total\"")))

(deftest duration-settings-on-other-number-styles-test
  (mt/with-temporary-setting-values [custom-formatting {}]
    (testing "leftover duration settings do not change format of other number styles"
      (is (= (format-string {:number_style "decimal"})
             (format-string {:number_style       "decimal"
                             :duration_unit      "hour"
                             :duration_style     "narrow"
                             :duration_precision "minute"}))))))

(deftest duration-export-test
  (mt/with-temporary-setting-values [custom-formatting {}]
    (let [cols     [{:id 0, :name "Col"}]
          settings (fn [col-settings]
                     {:column_settings {(lib/column-name->column-settings-key "Col")
                                        (assoc col-settings :number_style "duration")}})]
      (testing "values are exported as Excel time with duration format"
        (is (= [[#inst "1899-12-31T00:01:12.000-00:00"] ["[h]:mm:ss"]]
               [(second (xlsx-export cols (settings {}) [[72]]))
                (second (xlsx-export cols (settings {}) [[72]] :parse-fn parse-format-strings))])))
      (testing "scale and duration unit are applied before conversion to days"
        (is (= [#inst "1899-12-31T00:01:12.000-00:00"]
               (second (xlsx-export cols
                                    (settings {:scale         60
                                               :duration_unit "millisecond"})
                                    [[1200]])))))
      (testing "value is rounded to precision, as in app"
        (is (= [#inst "1899-12-31T01:00:00.000-00:00"]
               (second (xlsx-export cols (settings {:duration_precision "minute"}) [[3599.5]])))))
      (testing "negative values are exported as text, since Excel cannot show negative times"
        (is (= [["-0:01:12"] ["-1m 12s"]]
               [(second (xlsx-export cols (settings {}) [[-72]]))
                (second (xlsx-export cols (settings {:duration_style "narrow"}) [[-72]]))])))
      (testing "prefix and suffix are added to negative values written as text"
        (is (= ["about -0:01:12 total"]
               (second (xlsx-export cols (settings {:prefix "about ", :suffix " total"}) [[-72]])))))
      (testing "values stay in duration unit when rows are not formatted"
        (is (= [72.0]
               (second (xlsx-export cols (settings {}) [[72]] :format-rows? false))))))))

(deftest ^:parallel scale-test
  (testing "scale is applied to data prior to export"
    (is (= [2.0]
           (second (xlsx-export [{:id 0, :name "Col"}]
                                {:column_settings {(lib/column-name->column-settings-key "Col") {:scale 2}}}
                                [[1.0]]))))))

(deftest ^:parallel misc-data-test
  (testing "nil values"
    (is (= [nil]
           (second (xlsx-export [{:id 0, :name "Col"}] {} [[nil]])))))
  (testing "Boolean values"
    (is (= [[true] [false]]
           (rest (xlsx-export [{:id 0, :name "Col"}] {} [[true] [false]])))))
  (testing "ints"
    (is (= [1.0]
           (second (xlsx-export [{:id 0, :name "Col"}] {} [[1]])))))
  (testing "bigints"
    (is (= [1.0]
           (second (xlsx-export [{:id 0, :name "Col"}] {} [[1N]])))))
  (testing "bigdecimals"
    (is (= [1.23]
           (second (xlsx-export [{:id 0, :name "Col"}] {} [[1.23M]])))))
  (testing "numbers that round to ints"
    (is (= [2.00001]
           (second (xlsx-export [{:id 0, :name "Col"}] {} [[2.00001]])))))
  (testing "numbers that do not round to ints"
    (is (= [123.123]
           (second (xlsx-export [{:id 0, :name "Col"}] {} [[123.123]])))))
  (testing "LocalDate"
    (is (= [#inst "2020-03-28T00:00:00.000-00:00"]
           (second (xlsx-export [{:id 0, :name "Col"}] {} [[#t "2020-03-28"]])))))
  (testing "LocalDateTime"
    (is (= [#inst "2020-03-28T10:12:06.681-00:00"]
           (second (xlsx-export [{:id 0, :name "Col"}] {} [[#t "2020-03-28T10:12:06.681"]])))))
  (testing "LocalTime"
    (is (= [#inst "1899-12-31T10:12:06.000-00:00"]
           (second (xlsx-export [{:id 0, :name "Col"}] {} [[#t "10:12:06.681"]])))))
  (testing "LocalDateTime formatted as a string; should be parsed when *parse-temporal-string-values* is true"
    (is (= ["2020-03-28T10:12:06.681"]
           (second (xlsx-export [{:id 0, :name "Col"}] {} [["2020-03-28T10:12:06.681"]]))))
    (is (= [#inst "2020-03-28T10:12:06.681"]
           (second (xlsx-export [{:id 0, :name "Col" :effective_type :type/Temporal}]
                                {}
                                [["2020-03-28T10:12:06.681"]]))))
    (testing "Values that are parseable as dates are not when effective_type is not temporal (#29708)"
      (doseq [value ["0001" "4161" "02" "2020-03-28T10:12:06.681"]]
        (is (= [value]
               (second (xlsx-export [{:id 0, :name "Col" :effective_type :type/Text}]
                                    {}
                                    [[value]])))))))
  (mt/with-metadata-provider (mt/id)
    (binding [driver/*driver* :h2]
      (testing "OffsetDateTime"
        (is (= [#inst "2020-03-28T13:33:06.000-00:00"]
               (second (xlsx-export [{:id 0, :name "Col"}] {} [[#t "2020-03-28T10:12:06Z-03:21"]])))))
      (testing "OffsetTime"
        (is (= [#inst "1899-12-31T10:12:06.000-00:00"]
               (second (xlsx-export [{:id 0, :name "Col"}] {} [[#t "10:12:06Z-03:21"]])))))
      (testing "ZonedDateTime"
        (is (= [#inst "2020-03-28T10:12:06.000-00:00"]
               (second (xlsx-export [{:id 0, :name "Col"}] {} [[#t "2020-03-28T10:12:06Z"]])))))))
  (testing "Strings representing country names/codes don't error when *parse-temporal-string-values* is true (#18724)"
    (is (= ["GB"]
           (second (xlsx-export [{:id 0, :name "Col"}] {} [["GB"]]))))
    (is (= ["Portugal"]
           (second (xlsx-export [{:id 0, :name "Col"}] {} [["Portugal"]])))))
  (testing "NaN and infinity values (#21343)"
    ;; These values apparently are represented as error codes, which are parsed here into keywords
    (is (= [:NUM]
           (second (xlsx-export [{:id 0, :name "Col"}] {} [[##NaN]]))))
    (is (= [:DIV0]
           (second (xlsx-export [{:id 0, :name "Col"}] {} [[##Inf]]))))
    (is (= [:DIV0]
           (second (xlsx-export [{:id 0, :name "Col"}] {} [[##-Inf]]))))))

(deftest ^:parallel large-integers-test
  (testing "integers outside +/-(2^53 - 1) are exported as text with every digit (#91287)"
    (doseq [[value expected] [[1234567890123456781 "1234567890123456781"]
                              ;; a double holds this one exactly, but it is text too, so a column doesn't mix both
                              [1234567890123456768 "1234567890123456768"]
                              [9007199254740992 "9007199254740992"]
                              [-9007199254740992 "-9007199254740992"]
                              [1234567890123456782 "1234567890123456782"]
                              [9007199254740993 "9007199254740993"]
                              [-9007199254740993 "-9007199254740993"]
                              [1234567890123456781N "1234567890123456781"]
                              [(biginteger 1234567890123456781) "1234567890123456781"]
                              [1234567890123456781M "1234567890123456781"]
                              [12345678901234567890123456789N "12345678901234567890123456789"]]]
      (testing (pr-str value)
        (is (= [expected]
               (second (xlsx-export [{:id 0, :name "Col"}] {} [[value]])))))))
  (testing "integers within +/-(2^53 - 1) stay numbers"
    (doseq [value [9007199254740991 -9007199254740991 (bigint 9007199254740991) 1000M 1.5M]]
      (testing (pr-str value)
        (is (= [(double value)]
               (second (xlsx-export [{:id 0, :name "Col"}] {} [[value]]))))))))

(deftest ^:parallel geographic-coordinates-test
  (testing "Geographic coordinates are correctly transformed"
    (is (= ["12.34560000° E"
            "12.34560000° W"
            "12.34560000° N"
            "12.34560000° S"
            "0.00000000° E"
            "0.00000000° N"]
           (second (xlsx-export [{:name "Lon+" :semantic_type :type/Longitude}
                                 {:name "Lon-" :semantic_type :type/Longitude}
                                 {:name "Lat+" :semantic_type :type/Latitude}
                                 {:name "Lat-" :semantic_type :type/Latitude}
                                 {:name "Lon0" :semantic_type :type/Longitude}
                                 {:name "Lat0" :semantic_type :type/Latitude}]
                                {}
                                [[12.3456 -12.3456 12.3456 -12.3456 0 0]]))))))

(defrecord ^:private SampleNastyClass [^String v])

(json/add-encoder
 SampleNastyClass
 (fn [obj, ^JsonGenerator json-generator]
   (.writeString json-generator (str (:v obj)))))

(defrecord ^:private SampleNastyClass2 [^Number v])

(json/add-encoder
 SampleNastyClass2
 (fn [obj, ^JsonGenerator json-generator]
   (.writeNumber json-generator (long (:v obj)))))

(defrecord ^:private AnotherNastyClass [^String v])

(deftest encode-strange-classes-test
  (testing (str "Make sure that we're piggybacking off of the JSON encoding logic when encoding strange values in "
                "XLSX (#5145, #5220, #5459)")
    (is (= ["Hello XLSX World!" "23" "{\"v\":\"No Encoder\"}"]
           (second (xlsx-export [{:name "val1"} {:name "val2"} {:name "val3"}]
                                {}
                                [[(SampleNastyClass. "Hello XLSX World!")
                                  (SampleNastyClass2. 23)
                                  (AnotherNastyClass. "No Encoder")]]))))))

(defn- parse-column-widths
  [^org.apache.poi.ss.usermodel.Sheet sheet]
  (let [^org.apache.poi.ss.usermodel.Row row (first (spreadsheet/into-seq sheet))]
    (for [i (range (.getLastCellNum row))]
      (.getColumnWidth sheet i))))

(defn- assert-non-default-widths
  [^org.apache.poi.ss.usermodel.Sheet sheet]
  (let [widths        (parse-column-widths sheet)
        default-width (* (.getDefaultColumnWidth sheet) 256)]
    (doseq [col-width widths]
      (is (not= default-width col-width)))))

(deftest ^:parallel auto-sizing-test
  (testing "Columns in export are autosized to fit their content"
    (xlsx-export [{:id 0, :name "Col1"} {:id 1, :name "Col2"}]
                 {}
                 [["a" "abcdefghijklmnopqrstuvwxyz"]]
                 :parse-fn assert-non-default-widths))
  (testing "Auto-sizing works when the number of rows is at or above the auto-sizing threshold"
    (binding [qp.xlsx/*auto-sizing-threshold* 2]
      (xlsx-export [{:id 0, :name "Col1"}]
                   {}
                   [["abcdef"] ["abcedf"]]
                   :parse-fn assert-non-default-widths)
      (xlsx-export [{:id 0, :name "Col1"}]
                   {}
                   [["abcdef"] ["abcedf"] ["abcdef"]]
                   :parse-fn assert-non-default-widths)))
  (testing "An auto-sized column does not exceed max-column-width (the width of 255 characters)"
    (let [[col-width] (xlsx-export [{:id 0, :name "Col1"}]
                                   {}
                                   [[(apply str (repeat 256 "0"))]]
                                   :parse-fn parse-column-widths)]
      (is (= 65280 col-width)))))

(deftest poi-tempfiles-test
  (testing "POI temporary files are cleaned up if output stream is closed before export completes (#19480)"
    (let [poifiles-directory      (io/file (str (System/getProperty "java.io.tmpdir") "/poifiles"))
          expected-poifiles-count (count (file-seq poifiles-directory))
          ;; TODO -- shouldn't these be using `with-open`?!
          bos                     (ByteArrayOutputStream.)
          os                      (BufferedOutputStream. bos)
          results-writer          (qp.si/streaming-results-writer :xlsx os)]
      (.close os)
      (qp.si/begin! results-writer {:data {:ordered-cols []}} {})
      (qp.si/finish! results-writer {:row_count 0})
      ;; No additional files should exist in the temp directory
      (is (= expected-poifiles-count (count (file-seq poifiles-directory))))))
  (testing "if the tempfile directory doesn't exist xlsx downloads still work"
    (with-open [bos (ByteArrayOutputStream.)
                os  (BufferedOutputStream. bos)]
      (doto (io/file (str (System/getProperty "java.io.tmpdir") "/poifiles"))
        (.delete))
      (let [results-writer (qp.si/streaming-results-writer :xlsx os)]
        (qp.si/begin! results-writer {:data {:ordered-cols []}} {})
        (qp.si/finish! results-writer {:row_count 0})
        (let [istr (ByteArrayInputStream. (.toByteArray bos))]
          (is (spreadsheet/workbook? (spreadsheet/load-workbook-from-stream istr))
              "not a valid workbook"))))))

(deftest dont-format-non-temporal-columns-as-temporal-columns-test
  (testing "Don't format columns with temporal semantic type as datetime unless they're actually datetimes (#18729)"
    (mt/dataset test-data
      (is (= [["CREATED_AT"]
              [1.0]
              [2.0]]
             (xlsx-export [{:id             0
                            :semantic_type  :type/CreationTimestamp
                            :unit           :month-of-year
                            :name           "CREATED_AT"
                            :effective_type :type/Integer
                            :base_type      :type/Integer}]
                          {}
                          [[1]
                           [2]]))))))

(deftest ambiguous-column-types-dont-error
  (testing "Ambiguous column types (eg. `:type/SnowflakeVariant` will not throw an exception. (#46981)"
    (mt/dataset test-data
      (is (= [["CREATED_AT"]
              [1.0]
              [2.0]]
             (xlsx-export [{:id             0
                            :unit           :month-of-year
                            :name           "CREATED_AT"
                            :effective_type :type/SnowflakeVariant
                            :base_type      :type/SnowflakeVariant}]
                          {}
                          [[1]
                           [2]]))))))

(deftest number-of-characters-cell-test
  (testing "When the number of characters exceeds *number-of-characters-cell*, the excess part will be truncated."
    (binding [qp.xlsx/*number-of-characters-cell* 5]
      (is (= ["abcde"]
             (second (xlsx-export [{:id 0, :name "Col"}] {} [["abcdefghijklmnopqrstuvwxyz"]])))))))

(deftest number-of-characters-cell-non-string-test
  (testing "Non-string values (e.g. dictionaries) are truncated like strings (#80572)"
    (binding [qp.xlsx/*number-of-characters-cell* 5]
      (is (= ["{\"a\":"]
             (second (xlsx-export [{:id 0, :name "Col"}] {} [[{:a "verylong"}]]))))))
  (testing "A dictionary longer than Excel's real limit no longer fails the download (#80572)"
    (is (= 32767
           (count (first (second (xlsx-export [{:id 0, :name "Col"}] {}
                                              [[{:a (apply str (repeat 40000 "x"))}]]))))))))

(deftest converted-timezone-wall-clock-test
  (testing "convert-timezone column keeps its wall-clock time in formatted export (#70417)"
    (mt/with-metadata-provider (mt/id)
      (binding [driver/*driver* :h2]
        (let [col  {:name "converted", :base_type :type/DateTimeWithLocalTZ, :converted_timezone "America/Denver"}
              rf   ((format-rows/format-rows {} (fn [_metadata] conj)) {:cols [col]})
              rows (transduce identity rf [[#t "2024-04-16T00:00:00"]])]
          (is (= [["2024-04-16T00:00:00-06:00"]] rows))
          (is (= [#inst "2024-04-16T00:00:00.000-00:00"]
                 (second (xlsx-export [col] {} rows)))))))))
