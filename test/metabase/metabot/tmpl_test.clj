(ns metabase.metabot.tmpl-test
  (:require
   [clojure.test :refer :all]
   [metabase.metabot.tmpl :as te]))

(deftest ^:parallel code-fence-is-longer-than-any-backtick-line-test
  (testing "content with no line that starts with backticks gets three backticks"
    (is (= "```sql\nSELECT 1\n```\n" (te/code "SELECT 1" "sql")))
    (is (= "```\nSELECT `a`\n```\n" (te/code "SELECT `a`"))))
  (testing "the fence is one backtick longer than the longest run of backticks that starts a line"
    (is (= "````sql\nSELECT 1\n```\n```sql\n````\n" (te/code "SELECT 1\n```\n```sql" "sql")))
    (is (= "``````\n`````\n``````\n" (te/code "`````"))))
  (testing "no content gives nil"
    (is (nil? (te/code nil "sql")))))
