(ns metabase.metabot.tools.charts.settings-test
  (:require
   [clojure.test :refer :all]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.tools.charts.settings :as chart-settings]
   [metabase.metabot.tools.error :as tools.error]
   [metabase.query-processor.core :as qp]
   [metabase.test :as mt]))

(defn- error-of
  "The code and message of the recoverable error that `thunk` throws."
  [thunk]
  (try
    (thunk)
    nil
    (catch clojure.lang.ExceptionInfo e
      (-> (ex-data e)
          (get tools.error/error-key)
          (select-keys [:class :code :message])))))

(defn- settings
  "The column settings of the formats `overrides` for `query`, worked out as Rasta, who may run it."
  [query overrides]
  (mt/with-test-user :rasta
    (chart-settings/column-settings query overrides)))

(defn- settings-error
  "The code and message of the recoverable error that [[settings]] throws."
  [query overrides]
  (error-of #(settings query overrides)))

(defn- venues-query
  "A query of the venues: count, share of cheap venues and an arithmetic rate per category."
  []
  (let [mp    (mt/metadata-provider)
        price (lib.metadata/field mp (mt/id :venues :price))]
    (as-> (lib/query mp (lib.metadata/table mp (mt/id :venues))) q
      (lib/breakout q (lib.metadata/field mp (mt/id :venues :category_id)))
      (lib/aggregate q (lib/count))
      (lib/aggregate q (lib/share (lib/< price 2)))
      (lib/aggregate q (lib/with-expression-name (lib// (lib/sum price) (lib/* 4 (lib/count))) "price_rate")))))

(defn- native-query
  []
  (mt/native-query {:query (str "SELECT CATEGORY_ID, COUNT(*) AS n, AVG(PRICE) / 4.0 AS conversion_rate "
                                "FROM VENUES GROUP BY CATEGORY_ID")}))

(deftest ^:parallel column-settings-keys-test
  (testing "settings go under the key the frontend gives a column: its name in the results"
    (is (= {"[\"name\",\"price_rate\"]" {:number_style "percent" :decimals 1}
            "[\"name\",\"share\"]"      {:number_style "percent" :decimals 2}}
           (settings (venues-query) [{:column "price_rate" :format "percent" :decimals 1}
                                     {:column "share" :format "percent" :decimals 2}]))))
  (testing "a SQL alias is matched in the letter case the database gives it"
    (is (= {"[\"name\",\"CONVERSION_RATE\"]" {:number_style "percent" :decimals 1}}
           (settings (native-query) [{:column "conversion_rate" :format "percent" :decimals 1}])))))

(deftest ^:parallel percentage-metadata-test
  (testing "a percentage column that the frontend already shows as a percent needs no format of its own"
    (is (nil? (settings (venues-query) [{:column "share" :format "percent"}]))))
  (testing "an explicit number of decimals is still kept, with the format"
    (is (= {"[\"name\",\"share\"]" {:number_style "percent" :decimals 0}}
           (settings (venues-query) [{:column "share" :format "percent" :decimals 0}])))))

(deftest ^:parallel string-keys-test
  (testing "the model's arguments can come with string keys"
    (is (= {"[\"name\",\"price_rate\"]" {:number_style "percent"}}
           (settings (venues-query) [{"column" "price_rate" "format" "percent"}])))))

(deftest ^:parallel display-name-test
  (testing "a column can be named as it was shown"
    (is (= {"[\"name\",\"count\"]" {:decimals 0}}
           (settings (venues-query) [{:column "Count" :decimals 0}])))))

(deftest ^:parallel omitted-column-test
  (let [mp    (mt/metadata-provider)
        price (lib.metadata/field mp (mt/id :venues :price))
        rate  (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                  (lib/aggregate (lib/with-expression-name (lib// (lib/sum price) 400) "rate")))]
    (testing "a single numeric column can be left unnamed"
      (is (= {"[\"name\",\"count\"]" {:decimals 0}}
             (settings (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                           (lib/breakout (lib.metadata/field mp (mt/id :venues :category_id)))
                           (lib/aggregate (lib/count)))
                       [{:decimals 0}]))
          "a numeric breakout or key doesn't count")
      (is (= {"[\"name\",\"rate\"]" {:number_style "percent"}}
             (settings rate [{:format "percent"}]))))
    (testing "a numeric breakout of an earlier stage doesn't count either"
      (is (= {"[\"name\",\"rate\"]" {:number_style "percent"}}
             (settings (as-> (lib/query mp (lib.metadata/table mp (mt/id :venues))) q
                         (lib/breakout q price)
                         (lib/aggregate q (lib/with-expression-name (lib// (lib/count) 100) "rate"))
                         (lib/append-stage q)
                         (lib/filter q (lib/> (first (lib/filterable-columns q)) 1)))
                       [{:format "percent"}]))))
    (testing "with several numeric columns, the column must be named, and none is picked silently"
      (is (=? {:code    ::chart-settings/column-needed
               :message #".*Their columns are: \"CATEGORY_ID\", \"count\", \"share\", \"price_rate\"\."}
              (settings-error (venues-query) [{:format "percent"}]))))
    (testing "a numeric column that shares its label with another must be named, since the results rename one"
      (is (=? {:code ::chart-settings/column-needed}
              (settings-error (mt/native-query {:query "SELECT 'A' AS v, 0.423 AS v"}) [{:format "percent"}]))))))

(deftest ^:parallel invalid-targets-test
  (testing "an unknown column lists the columns there are"
    (is (=? {:class   :recoverable
             :code    ::chart-settings/unknown-column
             :message "The results have no column named \"rate\". Their columns are: \"CATEGORY_ID\", \"count\", \"share\", \"price_rate\"."}
            (settings-error (venues-query) [{:column "rate" :format "percent"}]))))
  (testing "two formats of one column, with the columns there are"
    (is (=? {:code    ::chart-settings/duplicate-column
             :message #".*The columns are: \"CATEGORY_ID\", \"count\", \"share\", \"price_rate\"\."}
            (settings-error (venues-query) [{:column "price_rate" :format "percent"}
                                            {:column "PRICE_RATE" :decimals 1}]))))
  (testing "a column that doesn't hold numbers"
    (let [mp    (mt/metadata-provider)
          names (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                    (lib/breakout (lib.metadata/field mp (mt/id :venues :name)))
                    (lib/aggregate (lib/count)))]
      (is (=? {:code    ::chart-settings/non-numeric-column
               :message #".*The numeric columns are: \"count\"\."}
              (settings-error names [{:column "NAME" :format "percent"}])))))
  (testing "a format that sets nothing, with the columns there are"
    (is (=? {:code    ::chart-settings/empty-column-format
             :message #".*The columns are: \"CATEGORY_ID\", .*"}
            (settings-error (venues-query) [{:column "price_rate"}])))))

(deftest ^:parallel unknown-columns-test
  (testing "when a SQL query's columns can't be worked out, a named column is taken as given"
    (is (= {"[\"name\",\"x\"]" {:number_style "percent"}}
           (settings (mt/native-query {:query "SELECT FROM NOWHERE"}) [{:column "x" :format "percent"}]))))
  (testing "and a format must name its column"
    (is (=? {:code    ::chart-settings/column-needed
             :message #".*Their columns can't be worked out here\."}
            (settings-error (mt/native-query {:query "SELECT FROM NOWHERE"}) [{:format "percent"}])))))

(deftest non-jdbc-driver-test
  (testing "only a JDBC driver works out a query's columns without running it"
    (is (true? (#'chart-settings/metadata-without-running? (native-query))))
    (mt/with-dynamic-fn-redefs [driver.u/database->driver (constantly :mongo)]
      (is (false? (#'chart-settings/metadata-without-running? (native-query))))))
  (testing "a SQL query on a database whose driver would run it to find its columns isn't run"
    (mt/with-dynamic-fn-redefs [chart-settings/metadata-without-running? (constantly false)
                                qp/result-metadata                       (fn [& _] (throw (ex-info "ran it" {})))]
      (is (= {"[\"name\",\"conversion_rate\"]" {:number_style "percent"}}
             (settings (native-query) [{:column "conversion_rate" :format "percent"}]))))))

(deftest permissions-test
  (testing "a query that the user may not run gets no column lookup, and its columns aren't named"
    (mt/with-no-data-perms-for-all-users!
      (doseq [query [(venues-query) (native-query)]]
        (let [error (settings-error query [{:column "nope" :format "percent"}])]
          (is (=? {:code ::chart-settings/query-not-permitted} error))
          (is (not (re-find #"(?i)price_rate|category_id|conversion_rate" (:message error)))))))))

(deftest ^:parallel no-overrides-test
  (testing "no formats, no settings, and the query's columns aren't worked out"
    (is (nil? (chart-settings/column-settings {:not "a query"} nil)))
    (is (nil? (chart-settings/column-settings {:not "a query"} [])))))

(deftest ^:parallel merge-column-settings-test
  (testing "each setting of a column replaces that setting, and the rest are kept"
    (is (= {"[\"name\",\"rate\"]"  {:number_style "percent" :decimals 1}
            "[\"name\",\"count\"]" {:decimals 0}}
           (chart-settings/merge-column-settings
            {"[\"name\",\"rate\"]"  {:number_style "percent" :decimals 2}
             "[\"name\",\"count\"]" {:decimals 0}}
            {"[\"name\",\"rate\"]" {:decimals 1}}))))
  (testing "settings that went through JSON with keyword keys merge with the same column's"
    (is (= {"[\"name\",\"rate\"]" {:number_style "percent" :decimals 1}}
           (chart-settings/merge-column-settings
            {(keyword "[\"name\",\"rate\"]") {"number_style" "percent"}}
            {"[\"name\",\"rate\"]" {:decimals 1}}))))
  (testing "nothing on either side is nil"
    (is (nil? (chart-settings/merge-column-settings nil nil)))))

(deftest ^:parallel column-formats-test
  (testing "column settings read back as the model gives them, leaving out settings it can't give"
    (is (= [{:column "rate" :format "percent" :decimals 1}
            {:column "count" :decimals 0}]
           (chart-settings/column-formats
            {"[\"name\",\"rate\"]"          {:number_style "percent" :decimals 1}
             "[\"name\",\"count\"]"         {:decimals 0 :prefix "#"}
             "[\"name\",\"label\"]"         {:prefix "#"}
             "[\"ref\",[\"field\",1,null]]" {:number_style "percent"}})))))
