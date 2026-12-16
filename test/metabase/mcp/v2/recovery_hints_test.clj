(ns metabase.mcp.v2.recovery-hints-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.mcp.v2.message :as message]
   [metabase.mcp.v2.recovery-hints :as recovery-hints]))

(set! *warn-on-reflection* true)

(deftest ^:parallel ambiguous-field-hint-test
  (is (= (str "Call \"browse_data\" with action \"get_fields\" for "
              "the table to list its columns with their numeric ids.")
         (some-> (recovery-hints/recovery-hint {:error :ambiguous-field}) message/render))))

(deftest ^:parallel cross-database-hint-test
  (doseq [error [:cross-database-card :cross-database-measure :cross-database-segment :cross-database-table]]
    (testing error
      (is (= (str "Don't combine data from two databases in Metabase (two different `database_id`s) in one query, "
                  "in a structured query or in SQL. Tell the user that you can't combine data from these two "
                  "databases in one query, and say what you can do instead.")
             (some-> (recovery-hints/recovery-hint {:error error}) message/render))))))

(deftest ^:parallel ambiguous-database-name-hint-test
  (is (= (str "Use a numeric table id in `source-table:` (from \"browse_data\" "
              "action \"list_tables\"), which needs no database name at all.")
         (some-> (recovery-hints/recovery-hint {:error :ambiguous-database-name}) message/render))))

(deftest ^:parallel metric-as-source-card-hint-test
  (testing "names the numeric source and the numeric metric reference"
    (is (= (str "Use numeric IDs here: metric 7 needs `\"source-table\": 3`. "
                "Then reference the metric by its numeric ID: `aggregation: [[\"metric\", {}, 7]]`.")
           (some-> (recovery-hints/recovery-hint {:error          :metric-as-source-card
                                                  :metric-ids     [7]
                                                  :usable-sources {7 {:source-table 3}}})
                   message/render))))
  (testing "gives no hint when the metric has no usable source"
    (is (nil? (recovery-hints/recovery-hint {:error          :metric-as-source-card
                                             :metric-ids     [7]
                                             :usable-sources {}})))))

(deftest ^:parallel card-source-hints-test
  (testing "a card that the user cannot run gives a step that says not to retry"
    (is (= (str "Tell the user that they need access to the data and the saved questions under it. "
                "Do not retry with other columns or with another query on it.")
           (some-> (recovery-hints/recovery-hint {:error :card-source-not-runnable}) message/render)))
    (testing "names no product, as the error line above it names the application of a white-labelled instance"
      (is (= (str "Tell the user that no query on it can run. "
                  "Do not retry with other columns or with another query on it.")
             (some-> (recovery-hints/recovery-hint {:error :card-source-preprocessing-failed}) message/render)))))
  (testing "a card while nested queries are disabled gives a step that says why and not to retry"
    (is (= (str "Tell the user that nested queries are disabled, so no query on a saved question, model or metric "
                "can run. Do not retry with other columns or with another query on it.")
           (some-> (recovery-hints/recovery-hint {:error :card-source-nested-queries-disabled}) message/render)))))
