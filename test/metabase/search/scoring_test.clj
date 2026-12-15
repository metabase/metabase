(ns metabase.search.scoring-test
  (:require
   [clojure.test :refer :all]
   [malli.core :as mc]
   [metabase.bookmarks.api :as bookmarks.api]
   [metabase.search.config :as search.config]
   [metabase.search.scoring :as scoring]))

(deftest normalize-text-test
  (testing "normalize-text lower-cases, strips commas, collapses whitespace runs, and trims"
    (are [in out] (= out (scoring/normalize-text in))
      "Sales, Revenue"     "sales revenue"
      "Sales,  Revenue"    "sales revenue"
      "  Sales   Revenue " "sales revenue"
      "Sales,Revenue"      "sales revenue"
      "SALES"              "sales"
      ""                   "")))

(deftest ^:parallel bookmark-models-test
  (is (= (into #{} (filter search.config/all-models) (mc/children (mc/deref bookmarks.api/Models)))
         (set (map name (keys @#'scoring/bookmark-models))))))
