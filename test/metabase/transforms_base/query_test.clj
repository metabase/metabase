(ns metabase.transforms-base.query-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.test :as mt]
   [metabase.transforms-base.query :as transforms-base.query]))

(set! *warn-on-reflection* true)

(defn- reported-position
  "The position Postgres reports for the first character of `token` in `statement`, counted in characters from 1."
  [^String statement token]
  (inc (.codePointCount statement 0 (int (str/index-of statement token)))))

(defn- run-error-message
  "The message of a Postgres-shaped failure of `statements` at the character `token` of the first one, as a run of a
  transform reading `query` reports it."
  [query statements token]
  (ex-message (#'transforms-base.query/source-sql-error
               {:source {:type :query, :query query}}
               (ex-info (str "ERROR: syntax error at or near \"" token "\"\n  Position: "
                             (reported-position (first statements) token))
                        {:queries (mapv vector statements)}))))

(deftest run-error-reports-positions-only-within-transform-sql-test
  (let [mp     (mt/metadata-provider)
        sql    "SELECT * FORM t"
        native (lib/native-query mp sql)]
    (testing "a position in the SQL of the transform becomes the position in that SQL"
      (is (= (str "ERROR: syntax error at or near \"FORM\"\n  Position: " (inc (str/index-of sql "FORM")))
             (run-error-message native [(str "CREATE TABLE \"public\".\"t\" AS " sql)] "FORM"))))
    (testing "a target name with a character outside the Basic Multilingual Plane counts as one character"
      (is (= (str "ERROR: syntax error at or near \"FORM\"\n  Position: " (inc (str/index-of sql "FORM")))
             (run-error-message native [(str "CREATE TABLE \"public\".\"t😀\" AS " sql)] "FORM"))))
    (testing "a position outside the SQL of the transform is removed"
      (is (= "ERROR: syntax error at or near \"CREATE\""
             (run-error-message native [(str "CREATE TABLE \"public\".\"t\" AS " sql)] "CREATE"))))
    (testing "a position in a run of several statements is removed"
      (is (= "ERROR: syntax error at or near \"FORM\""
             (run-error-message native
                                [(str "CREATE TABLE \"public\".\"t\" AS " sql) "DELETE FROM \"public\".\"u\""]
                                "FORM"))))
    (testing "a position in SQL compiled from an MBQL query is removed"
      (is (= "ERROR: syntax error at or near \"FORM\""
             (run-error-message (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                [(str "CREATE TABLE \"public\".\"t\" AS " sql)]
                                "FORM"))))))
