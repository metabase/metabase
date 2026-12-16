(ns metabase.formatter.impl-test
  (:refer-clojure :exclude [format])
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.formatter.impl :as formatter]
   [metabase.lib.core :as lib]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(defn- format-with-field-id
  [value viz]
  (str ((formatter/number-formatter {:id 1 :field_ref [:field 1 nil]}
                                    {:column_settings
                                     {(lib/field-id->column-settings-key 1) viz}})
        value)))

(defn- format-with-colname-key
  "Include both field-id and column-name keys in column settings #55066"
  [value viz]
  (str ((formatter/number-formatter {:id 1 :name "FOO"}
                                    {:column_settings
                                     {(lib/column-name->column-settings-key "FOO") viz}})
        value)))

(defn- format-with-field-id-and-colname-keys
  "Include both field-id and column-name keys in column settings #55066"
  [value viz]
  (str ((formatter/number-formatter {:id 1 :name "FOO"}
                                    {:column_settings
                                     {(lib/field-id->column-settings-key 1) {:view_as nil}
                                      (lib/column-name->column-settings-key "FOO") viz}})
        value)))

(def ^:private formatters
  [{:name " field-id only"
    :fmt-fn format-with-field-id}
   {:name " column-name only"
    :fmt-fn format-with-colname-key}
   {:name " both field-id and column-name"
    :fmt-fn format-with-field-id-and-colname-keys}])

(deftest regular-number-formatting
  (doseq [{:keys [name fmt-fn]} formatters]
    (let [value    12345.5432
          fmt-part (partial fmt-fn value)]
      (testing (str "Regular Number formatting" name)
        (is (= "12,345.54" (fmt-part nil)))
        (is (= "12*345^54" (fmt-part {:number_separators "^*"})))
        (is (= "prefix12,345.54suffix" (fmt-part {:prefix "prefix"
                                                  :suffix "suffix"})))
        (is (= "12,345.54" (fmt-part {:decimals 2})))
        (is (= "12,345.5432000" (fmt-part {:decimals 7})))
        (is (= "12,346" (fmt-part {:decimals 0})))
        (is (= "2" (fmt-fn 2 nil)))))))

(deftest duration-formatting-test
  (doseq [{:keys [name fmt-fn]} formatters]
    (testing (str "Duration formatting" name)
      (is (= "0:01:12" (fmt-fn 72 {:number_style "duration"})))
      (is (= "1h 2m 3s" (fmt-fn 3723 {:number_style   "duration"
                                      :duration_style "narrow"})))
      (is (= "0:01:12" (fmt-fn 72000 {:number_style  "duration"
                                      :duration_unit "millisecond"})))
      (is (= "0:01:12" (fmt-fn 1.2 {:number_style "duration"
                                    :scale        60})))
      (is (= "about 0:01:12 total" (fmt-fn 72 {:number_style "duration"
                                               :prefix       "about "
                                               :suffix       " total"})))
      (is (= "1.234:05:06,500" (fmt-fn 4442706.5 {:number_style       "duration"
                                                  :duration_precision "millisecond"
                                                  :number_separators  ",."})))
      (is (= "1:02:03" (fmt-fn 3723.25 {:number_style "duration"
                                        :decimals     3}))))))

(deftest duration-ignores-percentage-semantic-type-test
  (is (= "0:01:12"
         (str ((formatter/number-formatter {:id 1 :name "FOO" :semantic_type :type/Percentage}
                                           {:column_settings
                                            {(lib/column-name->column-settings-key "FOO") {:number_style "duration"}}})
               72)))))

(deftest duration-global-separators-test
  (mt/with-temporary-setting-values [custom-formatting {:type/Number {:number_separators ",."}}]
    (is (= "1.234:05:06" (format-with-field-id 4442706 {:number_style "duration"})))))

(deftest scientific-notation-formatting-test
  (doseq [{:keys [name fmt-fn]} formatters]
    (let [value    12345.5432
          fmt-part (partial fmt-fn value)]
      (testing (str "Scientific notation formatting" name)
        (is (= "1.23E4" (fmt-part {:number_style "scientific"})))
        (is (= "1.23E4" (fmt-part {:number_style "scientific"
                                   :decimals     2})))
        (is (= "1.2346E4" (fmt-part {:number_style "scientific"
                                     :decimals     4})))
        (is (= "1E0" (fmt-fn 1 {:number_style "scientific"})))
        (is (= "1.2E1" (fmt-fn 12 {:number_style "scientific"})))
        (is (= "1.23E2" (fmt-fn 123 {:number_style "scientific"})))
        (is (= "1.23E3" (fmt-fn 1234 {:number_style "scientific"})))
        (is (= "1.23E4" (fmt-fn 12345 {:number_style "scientific"})))
        (is (= "-1E0" (fmt-fn -1 {:number_style "scientific"})))
        (is (= "-1.2E1" (fmt-fn -12 {:number_style "scientific"})))
        (is (= "-1.23E2" (fmt-fn -123 {:number_style "scientific"})))
        (is (= "-1.23E3" (fmt-fn -1234 {:number_style "scientific"})))
        (is (= "-1.23E4" (fmt-fn -12345 {:number_style "scientific"})))))))

(deftest percentage-formatting-test
  (doseq [{:keys [name fmt-fn]} formatters]
    (let [value    12345.5432
          fmt-part (partial fmt-fn value)]
      (testing (str "Percentage formatting" name)
        (is (= "1,234,554.32%" (fmt-part {:number_style "percent"})))
        (is (= "1.234.554,3200%" (fmt-part {:number_style      "percent"
                                            :decimals          4
                                            :number_separators ",."})))
        (is (= "10%" (fmt-fn 0.1 {:number_style "percent"})))
        (is (= "1%" (fmt-fn 0.01 {:number_style "percent"})))
        (is (= "0%" (fmt-fn 0.000000 {:number_style "percent"})))
        ;; With default formatting (2 digits) and zero trimming, we get 0%
        (is (= "0%" (fmt-fn 0.0000001 {:number_style "percent"})))
        ;; Requiring 2 digits adds zeros
        (is (= "0.00%" (fmt-fn 0.0000001 {:number_style "percent"
                                          :decimals     2})))
        ;; You need at least 5 digits (not the scale by 100 for percents) to show the low value
        (is (= "0.00001%" (fmt-fn 0.0000001 {:number_style "percent"
                                             :decimals     5})))))))

(deftest natural-formatting-test
  (doseq [{:keys [name fmt-fn]} formatters]
    (testing (str "Natural formatting" name)
      ;; basically, for numbers greater than 1, round to 2 decimal places,
      ;; and do not display decimals if they end up as zeroes
      ;; for numbers less than 1, round to 2 significant-figures,
      ;; and show as many decimals as necessary to display these 2 sig-figs
      (is (= ["2"    "0"]       [(fmt-fn 2 nil)       (fmt-fn 0 nil)]))
      (is (= ["2.1"  "0.1"]     [(fmt-fn 2.1 nil)     (fmt-fn 0.1 nil)]))
      (is (= ["0.57" "-0.57"]   [(fmt-fn 0.57 nil)    (fmt-fn -0.57 nil)]))
      (is (= ["2.57" "-2.57"]   [(fmt-fn 2.57 nil)    (fmt-fn -2.57 nil)]))
      (is (= ["-0.22" "-1.34"]  [(fmt-fn -0.2222 nil) (fmt-fn -1.345 nil)]))
      (is (= ["2.01" "0.01"]    [(fmt-fn 2.01 nil)    (fmt-fn 0.01 nil)]))
      (is (= ["2"    "0.001"]   [(fmt-fn 2.001 nil)   (fmt-fn 0.001 nil)]))
      (is (= ["2.01" "0.006"]   [(fmt-fn 2.006 nil)   (fmt-fn 0.006 nil)]))
      (is (= ["2"    "0.0049"]  [(fmt-fn 2.0049 nil)  (fmt-fn 0.0049 nil)]))
      (is (= ["2"    "0.005"]   [(fmt-fn 2.00499 nil) (fmt-fn 0.00499 nil)]))
      ;; Test small numbers with many decimal places
      (is (= ["2"    "0.0014"]  [(fmt-fn 2.0013593702702702702M nil)
                                 (fmt-fn 0.0013593702702702702M nil)]))
      (is (= ["2"    "0.000012"] [(fmt-fn 2.0000123456789M nil)
                                  (fmt-fn 0.0000123456789M nil)])))))

(deftest currency-formatting-test
  (doseq [{:keys [name fmt-fn]} formatters]
    (let [value  12345.5432
          fmt-part (partial fmt-fn value)]
      (testing (str "Currency formatting" name)
        (testing "defaults to USD and two decimal places and symbol"
          (is (= "$12,345.54" (fmt-part {:number_style       "currency"
                                         :currency_in_header false}))))
        (testing "Defaults to currency when there is a currency style"
          (is (= "$12,345.54" (fmt-part {:currency_style     "symbol"
                                         :currency_in_header false}))))
        (testing "Defaults to currency when there is a currency"
          (is (= "$12,345.54" (fmt-part {:currency           "USD"
                                         :currency_in_header false}))))
        (testing "respects the number of decimal places when specified"
          (is (= "$12,345.54320" (fmt-part {:currency           "USD"
                                            :decimals           5
                                            :currency_in_header false}))))
        (testing "Other currencies"
          (is (= "AED12,345.54" (fmt-part {:currency           "AED"
                                           :currency_in_header false})))
          (is (= "12,345.54 Cape Verdean escudos"
                 (fmt-part {:currency           "CVE"
                            :currency_style     "name"
                            :currency_in_header false})))
          (testing "which have no 'cents' and thus no decimal places"
            (is (= "Af12,346" (fmt-part {:currency           "AFN"
                                         :currency_in_header false})))
            (is (= "₡12,346" (fmt-part {:currency           "CRC"
                                        :currency_in_header false})))
            (is (= "ZK12,346" (fmt-part {:currency           "ZMK"
                                         :currency_in_header false})))))
        (testing "Understands name, code, and symbol"
          (doseq [[style expected] [["name" "12,345.54 Czech Republic korunas"]
                                    ["symbol" "Kč12,345.54"]
                                    ["code" "CZK 12,345.54"]]]
            (is (= expected (fmt-part {:currency           "CZK"
                                       :currency_style     style
                                       :currency_in_header false}))
                style)))))))

(deftest currency-position-formatting-test
  (doseq [{:keys [name fmt-fn]} formatters]
    (testing (str "Currency label position" name)
      (let [settings {:currency           "EUR"
                      :currency_in_header false}]
        (doseq [[style position expected]
                [["symbol" nil "€-1,234.56"]
                 ["symbol" "before" "€-1,234.56"]
                 ["symbol" "after" "-1,234.56\u00a0€"]
                 ["code" "after" "-1,234.56\u00a0EUR"]
                 ["narrowSymbol" "before" "€-1,234.56"]
                 ["narrowSymbol" "after" "-1,234.56\u00a0€"]
                 ["name" "before" "-1,234.56 euros"]
                 ["name" "after" "-1,234.56 euros"]]]
          (is (= expected (fmt-fn -1234.56 (assoc settings
                                                  :currency_style style
                                                  :currency_position position)))))
        (testing "Header currency labels stay out of the cell"
          (is (= "1,234.56" (fmt-fn 1234.56 (assoc settings
                                                   :currency_position "after"
                                                   :currency_in_header true)))))
        (testing "Custom affixes surround the amount and currency label"
          (is (= "Total: 1,234.56\u00a0€ incl. tax"
                 (fmt-fn 1234.56 (assoc settings
                                        :currency_position "after"
                                        :prefix "Total: "
                                        :suffix " incl. tax")))))))))

(deftest currency-position-inheritance-test
  (mt/with-temporary-setting-values [custom-formatting {:type/Currency {:currency_position "after"}}]
    (let [col      {:name "Price", :semantic_type :type/Price, :base_type :type/Float}
          settings {:currency "EUR", :currency_in_header false}
          fmt      (fn [col column-settings]
                     (str ((formatter/number-formatter
                            col {:column_settings {(lib/column-name->column-settings-key "Price") column-settings}})
                           2)))]
      (testing "Columns inherit the instance position"
        (is (= "2.00\u00a0€" (fmt col settings))))
      (testing "Field formatting overrides the instance position"
        (is (= "€2.00" (fmt (assoc col :settings {:currency_position "before"}) settings))))
      (testing "Question column formatting overrides field formatting"
        (is (= "2.00\u00a0€" (fmt (assoc col :settings {:currency_position "before"})
                                  (assoc settings :currency_position "after"))))))))

(deftest column-settings-formatting-test
  (letfn [(fmt-with-type
            ([type value] (fmt-with-type type value nil))
            ([type value decimals]
             (let [fmt-fn (formatter/number-formatter {:id 1
                                                       :field_ref [:field 1 nil]
                                                       :effective_type type}
                                                      {:column_settings
                                                       {(lib/field-id->column-settings-key 1)
                                                        (merge
                                                         {:effective_type type}
                                                         (when decimals {:decimals decimals}))}})]
               (str (fmt-fn value)))))]
    (testing "Integer formatting"
      (is (= "3" (fmt-with-type :type/Integer 3)))
      (is (= "3" (fmt-with-type :type/Integer 3.0)))
      (is (= "3.0" (fmt-with-type :type/Integer 3 1))))
    (testing "Decimal formatting"
      (is (= "3" (fmt-with-type :type/Decimal 3)))
      (is (= "3" (fmt-with-type :type/Decimal 3.0)))
      (is (= "3.1" (fmt-with-type :type/Decimal 3.1)))
      (is (= "3.01" (fmt-with-type :type/Decimal 3.010)))
      (is (= "0.25" (fmt-with-type :type/Decimal 0.254))))))

(deftest relation-types-formatting-test
  (letfn [(fmt-with-type
            ([type value] (fmt-with-type type value nil))
            ([type value decimals]
             (let [fmt-fn (formatter/number-formatter {:id 1 :semantic_type type}
                                                      {:column_settings
                                                       {(lib/field-id->column-settings-key 1)
                                                        (merge
                                                         {:effective_type type}
                                                         (when decimals {:decimals decimals}))}})]
               (str (fmt-fn value)))))]
    (testing "Primary and foreign keys do not do special formatting"
      (is (= "1000" (fmt-with-type :type/PK 1000)))
      (is (= "1000" (fmt-with-type :type/FK 1000))))))

(deftest edge-case-formatting-test
  (testing "Does not throw on nils"
    (is (nil?
         ((formatter/number-formatter {:id 1}
                                      {:column_settings
                                       {(lib/field-id->column-settings-key 1)
                                        {:number_style "percent"}}})
          nil))))
  (testing "Does not throw on non-numeric types"
    (is (= "bob"
           ((formatter/number-formatter {:id 1}
                                        {:column_settings
                                         {(lib/field-id->column-settings-key 1)
                                          {:number_style "percent"}}})
            "bob")))))

(deftest coords-formatting-test
  (testing "Test the correctness of formatting longitude and latitude values"
    (is (= "12.34560000° E"
           (formatter/format-geographic-coordinates :type/Longitude 12.3456)))
    (is (= "12.34560000° W"
           (formatter/format-geographic-coordinates :type/Longitude -12.3456)))
    (is (= "12.34560000° N"
           (formatter/format-geographic-coordinates :type/Latitude 12.3456)))
    (is (= "12.34560000° S"
           (formatter/format-geographic-coordinates :type/Latitude -12.3456)))
    (testing "0 corresponds to the non-negative direction"
      (is (= "0.00000000° E"
             (formatter/format-geographic-coordinates :type/Longitude 0)))
      (is (= "0.00000000° N"
             (formatter/format-geographic-coordinates :type/Latitude 0))))
    (testing "A non-coordinate type just stringifies the value"
      (is (= "0.0"
             (formatter/format-geographic-coordinates :type/Froobitude 0))))
    (testing "We handle missing values"
      (is (= ""
             (formatter/format-geographic-coordinates :type/Longitude nil))))))

(deftest ambiguous-column-types-test
  (testing "Ambiguous column types (eg. `:type/SnowflakeVariant` pass through the formatter without error (#46981)"
    (let [format (fn [value viz]
                   (str ((formatter/number-formatter {:id 1
                                                      :base_type :type/SnowflakeVariant}
                                                     {:column_settings
                                                      {(lib/field-id->column-settings-key 1) viz}})
                         value)))]
      (is (= "variant works"
             (format "variant works" {}))))))

(def ^:private json-col
  {:name         "J"
   :display_name "J"
   :base_type    :type/JSON})

(deftest json-formatting-test
  (testing "Map values in JSON columns are formatted as JSON"
    (doseq [col [json-col
                 (assoc json-col :base_type :type/* :effective_type :type/JSON)]]
      (let [format (formatter/create-formatter "UTC" col {})]
        (is (= "{\"a.b\":1,\"c\":[\"x\",\"y\"]}"
               (format (doto (java.util.LinkedHashMap.) (.put "a.b" 1) (.put "c" ["x" "y"])))))
        (is (= "{\"a\":{\"b\":1}}"
               (format {:a {:b 1}}))))))
  (testing "String values and NULL in JSON columns do not change"
    (let [format (formatter/create-formatter "UTC" json-col {})]
      (is (= "{\"a\": 1}"
             (str (format "{\"a\": 1}"))))
      (is (= ""
             (str (format nil))))))
  (testing "Without formatting, JSON column values do not change"
    (let [format (formatter/create-formatter "UTC" json-col {} false)]
      (doseq [value [nil {"a" 1} "{\"a\": 1}"]]
        (is (= value (format value)))))))

(deftest global-settings-should-not-override-column-settings-test
  (testing "Column settings should take precedence over global currency settings"
    (mt/with-temporary-setting-values [custom-formatting {:type/Currency {:currency "AUD"
                                                                          :currency-style "symbol"
                                                                          :number-style "currency"}}]
      (let [column {:id 1
                    :name "SUBTOTAL"
                    :field_ref [:field 1 nil]
                    :effective_type :type/Currency}
            viz-settings {:column_settings
                          {(lib/field-id->column-settings-key 1) {:currency "GBP"
                                                                  :currency_style "symbol"
                                                                  :number_style "currency"
                                                                  :currency_in_header false}}
                          :qp/global-column-settings {:type/Currency {:currency "AUD"
                                                                      :currency_style "symbol"}}}
            formatter-fn (formatter/number-formatter column viz-settings)
            result (str (formatter-fn 1234.56))]
        (testing "Should use column-specific GBP currency, not global AUD currency"
          (is (str/starts-with? result "£")
              (str "Expected GBP symbol (£) but got: " result)))))))

(deftest scalar-flag-inserts-currency-inline
  (testing "When the scalar flag is passed to `number-formatter` it puts the currency inline"
    (let [column {:id 1
                  :name "SUBTOTAL"
                  :field_ref [:field 1 nil]
                  :effective_type :type/Currency}
          viz-settings {:column_settings
                        {(lib/field-id->column-settings-key 1) {:currency "GBP"
                                                                :currency_style "symbol"
                                                                :number_style "currency"}}}
          formatter-fn (formatter/number-formatter column viz-settings true)
          result (str (formatter-fn 1234.56))]
      (testing "Should use column-specific GBP currency, not global AUD currency"
        (is (str/starts-with? result "£")
            (str "Expected GBP symbol (£) but got: " result))))))

(deftest pivot-make-formatters-inlines-currency-test
  (testing "Pivot value formatters render the currency symbol inline even when currency-in-header is the default (UXW-4499).
            In-app pivot tables always show the currency symbol in the cell because measures have no column header to carry it."
    (let [col {:name "sum" :display_name "Sum" :base_type :type/Float :effective_type :type/Float :field_ref [:aggregation 0]}]
      (doseq [[label viz] [["currency-in-header unset (default)"
                            {:column_settings
                             {(lib/column-name->column-settings-key "sum") {:number_style "currency"
                                                                            :currency      "USD"}}}]
                           ["currency-in-header explicitly true"
                            {:column_settings
                             {(lib/column-name->column-settings-key "sum") {:number_style       "currency"
                                                                            :currency           "USD"
                                                                            :currency_in_header true}}}]]]
        (testing label
          (let [val-fmt (first (:val-formatters (formatter/make-formatters [col] [] [] [0] viz nil true)))]
            (is (= "$632.14" (str (val-fmt 632.14))))))))))
