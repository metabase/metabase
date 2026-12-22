(ns metabase.cli-usage.usage-test
  (:require
   [clojure.test :refer :all]
   [metabase.cli-usage.usage :as cli-usage]))

(deftest templatize-uri-test
  (testing "numeric path segments are replaced with :id"
    (is (= "/api/card/:id"           (cli-usage/templatize-uri "/api/card/134")))
    (is (= "/api/card/:id/query"     (cli-usage/templatize-uri "/api/card/134/query")))
    (is (= "/api/database/:id"       (cli-usage/templatize-uri "/api/database/2")))
    (is (= "/api/table/:id/fields"   (cli-usage/templatize-uri "/api/table/7/fields"))))
  (testing "multiple numeric segments"
    (is (= "/api/dashboard/:id/card/:id" (cli-usage/templatize-uri "/api/dashboard/5/card/42"))))
  (testing "UUID path segments are replaced with :uuid"
    (is (= "/api/card/:uuid/query"
           (cli-usage/templatize-uri "/api/card/abc12345-1234-1234-1234-123456789abc/query"))))
  (testing "non-numeric, non-UUID segments are left alone"
    (is (= "/api/search"                      (cli-usage/templatize-uri "/api/search")))
    (is (= "/api/collection/root/items"       (cli-usage/templatize-uri "/api/collection/root/items")))
    (is (= "/api/setting/site-name"           (cli-usage/templatize-uri "/api/setting/site-name")))))
