(ns metabase.metabot.util-test
  (:require
   [clojure.test :refer :all]
   [metabase.metabot.util :as metabot.u]))

(deftest ^:parallel fair-shares-test
  (testing "a size under an equal share gets all of it, and the others share the rest"
    (is (= [10 45 45] (metabot.u/fair-shares [10 100 200] 100)))
    (is (= [49 48 3] (metabot.u/fair-shares [150 150 3] 100))))
  (testing "sizes that fit get all of them"
    (is (= [10 20 30] (metabot.u/fair-shares [10 20 30] 100))))
  (testing "the part that does not divide evenly goes to the first sizes that are cut"
    (is (= [34 33 33] (metabot.u/fair-shares [50 50 50] 100)))))

(deftest ^:parallel apply-application-name-inflected-form-test
  (testing "a word that starts with Metabase and goes on with a case ending gets the name"
    (is (= "Slack ei ole yhdistetty Betamaseen."
           (metabot.u/apply-application-name "Slack ei ole yhdistetty Metabaseen." "Betamase")))))

(deftest ^:parallel extract-sql-content-native-test
  (testing "extracts SQL from normalized MBQL 5 and legacy query shapes"
    (are [expected query] (= expected (metabot.u/extract-sql-content query))
      "SELECT 1" {:stages [{:lib/type :mbql.stage/native
                            :native   "SELECT 1"}]}
      "SELECT 2" {:native {:query "SELECT 2"}})))

(deftest ^:parallel extract-sql-content-orphaned-query-test
  (testing "extracts SQL from orphaned string-keyed query shapes"
    (are [expected query] (= expected (metabot.u/extract-sql-content query))
      "SELECT 3" {"database" nil
                  "native"   {"query" "SELECT 3"}}
      "SELECT 4" {"database" nil
                  "stages"   [{"native" "SELECT 4"}]})))

(deftest ^:parallel extract-sql-content-multi-stage-test
  (testing "does not mistake the first stage of a multi-stage query for the whole query"
    (are [query] (nil? (metabot.u/extract-sql-content query))
      {:stages [{:lib/type :mbql.stage/native :native "SELECT 5"}
                {:lib/type :mbql.stage/mbql}]}
      {"stages" [{"native" "SELECT 6"}
                 {"lib/type" "mbql.stage/mbql"}]})))

(deftest ^:parallel extract-sql-content-non-native-test
  (testing "a non-native MBQL query has no SQL content"
    (is (nil? (metabot.u/extract-sql-content
               {:stages [{:lib/type :mbql.stage/mbql :source-table 1}]})))))
