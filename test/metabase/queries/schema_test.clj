(ns metabase.queries.schema-test
  (:require
   [clojure.test :refer :all]
   [malli.error :as me]
   [metabase.lib.core :as lib]
   [metabase.queries.schema :as queries.schema]
   [metabase.util.log.capture :as log.capture]
   [metabase.util.malli.registry :as mr]))

(deftest ^:parallel validate-query-test
  (is (= {:dataset_query {:stages [["Initial MBQL stage must have either :source-table or :source-card (but not both)"]]}}
         (me/humanize (mr/explain ::queries.schema/card
                                  {:id            1
                                   :collection_id nil
                                   :dataset_query {:lib/type :mbql/query, :database 2378, :stages [{:lib/type :mbql.stage/mbql}]}})))))

(deftest ^:parallel set-invalid-metadata-to-nil-test
  (is (= {:result_metadata nil}
         (lib/normalize ::queries.schema/card {:result_metadata [{}]}))))

(deftest ^:parallel nil-result-metadata-should-not-warn-test
  (log.capture/with-log-messages-for-level [messages [metabase.queries.schema :warn]]
    (is (= {:result_metadata nil}
           (lib/normalize ::queries.schema/card {:result_metadata nil})))
    (is (empty? (messages))
        "nil result_metadata should not produce a warning")))
