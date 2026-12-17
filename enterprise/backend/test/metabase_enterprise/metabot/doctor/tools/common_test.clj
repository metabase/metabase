(ns metabase-enterprise.metabot.doctor.tools.common-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.metabot.doctor.redact :as redact]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase-enterprise.metabot.doctor.tools.logs :as doctor.logs]
   [metabase-enterprise.metabot.doctor.tools.notification :as doctor.notification]
   [metabase-enterprise.metabot.doctor.tools.settings :as doctor.settings]
   [metabase-enterprise.metabot.doctor.tools.sign-in :as doctor.sign-in]
   [metabase-enterprise.metabot.doctor.tools.task-history :as doctor.task-history]
   [metabase-enterprise.metabot.doctor.tools.warehouse :as doctor.warehouse]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :test-users))

(deftest free-text-arguments-test
  (testing (str "no tool quotes a free-text argument: a start of a secret before a `...` that showed as [redacted] "
                "would tell a caller that the start is right")
    (mt/with-temp [:model/TaskHistory {task-id :id} {:task "sync" :db_id nil :status :success :logs []}]
      (mt/with-dynamic-fn-redefs [redact/secret-values (constantly ["hunter2xyz"])]
        (let [guess "hunte...x"]
          (is (= "[redacted]...x" ((redact/instance-redactor) guess)))
          (doseq [[tool args] [[doctor.logs/read-logs-tool {:namespace guess}]
                               [doctor.logs/read-logs-tool {:text guess}]
                               [doctor.logs/read-task-logs-tool {:task_id task-id :namespace guess}]
                               [doctor.logs/read-task-logs-tool {:task_id task-id :text guess}]
                               [doctor.warehouse/database-overview-tool {:name guess}]
                               [doctor.settings/settings-tool {:query guess}]
                               [doctor.settings/settings-tool {:keys [guess (str "MB_" guess)]}]
                               [doctor.notification/alerts-and-subscriptions-tool {:query guess}]
                               [doctor.sign-in/user-status-tool {:query guess}]
                               [doctor.sign-in/user-status-tool {:query (str guess "@example.com")}]
                               [doctor.task-history/task-history-tool {:since guess}]
                               [doctor.task-history/task-history-tool {:until guess}]
                               [doctor.task-history/task-history-tool {:task [guess]}]
                               [doctor.task-history/notification-task-history-tool {:since guess}]]]
            (testing (pr-str (:name (tools.core/declaration tool)) args)
              (let [out (mt/with-test-user :crowberto (:output (tools.core/handle tool args nil)))]
                (is (not (str/includes? out "[redacted]")))
                (is (not (str/includes? out "...x")))))))))))

(deftest ^:parallel error-text-test
  (testing "a multi-line error becomes one line"
    (is (= "ERROR: relation \"x\" does not exist Hint: check it Position: 15"
           (doctor.common/error-text "ERROR: relation \"x\" does not exist\n  Hint: check it\r\n  Position: 15\n"))))
  (testing "an error over the cap is shortened and ends with ..."
    (let [out (doctor.common/error-text (apply str (repeat 600 "e")))]
      (is (= 500 (count out)))
      (is (str/ends-with? out "e..."))))
  (testing "an error at the cap is not changed"
    (let [error (apply str (repeat 500 "e"))]
      (is (= error (doctor.common/error-text error)))))
  (testing "a shorter cap can be given"
    (is (= "eeeeeee..." (doctor.common/error-text (apply str (repeat 20 "e")) 10)))))

(deftest ^:parallel without-url-credentials-test
  (doseq [[why cases]
          {"a URL with nothing to hide does not change"
           {"https://metabase.example.com/base" "https://metabase.example.com/base"
            "no URL, me@example.com; a?b"       "no URL, me@example.com; a?b"}
           "the user name and the password do not show, also when the password holds an `@` or a `/`"
           {"https://me:pw@host.com/x"       "https://host.com/x"
            "https://me:p@ssw0rd@host/a.git" "https://host/a.git"
            "https://u:p/w@host.com/x"       "https://host.com/x"}
           "the query string, the fragment and the path parameters do not show"
           {"https://host/path?token=abc123"         "https://host/path?[not shown]"
            "https://host/path#token=abc123"         "https://host/path#[not shown]"
            "https://host/path;jsessionid=abc123"    "https://host/path;[not shown]"
            "https://me:pw@host/path?a=b#token=abc1" "https://host/path?[not shown]"}
           "with an `@` after a `?`, a `#` or a `;`, no part of a token or of a password shows"
           {"https://host/path?email=me@example.com&token=secret"   "https://[not shown]"
            "https://host/cb?redirect=https://a@b.com/x&sig=SECRET" "https://[not shown]"
            "https://host/p?token=abc@def"                          "https://[not shown]"
            "https://host/p#token=abc@def"                          "https://[not shown]"
            "https://host/p;token=abc@def"                          "https://[not shown]"
            "https://u:p?w@host.com/x?a=b"                          "https://[not shown]"}
           "an `@` in the path also removes the host"
           {"https://medium.com/@acme/post" "https://acme/post"}
           "each URL of a text is handled on its own"
           {"see \"https://u:pw@a.example.com\" or https://b.example.com/x?t=1 now"
            "see \"https://a.example.com\" or https://b.example.com/x?[not shown] now"}}
          [text expected] cases]
    (testing why
      (is (= expected (doctor.common/without-url-credentials text))))))

(deftest ^:parallel format-time-test
  (testing "a time is shown to the second, and nil as `not yet`"
    (is (= "2026-12-01T10:15:30Z" (doctor.common/format-time #t "2026-12-01T10:15:30.123Z")))
    (is (= "not yet" (doctor.common/format-time nil))))
  (testing "a time with no offset does not pass the schema"
    (is (thrown? clojure.lang.ExceptionInfo (doctor.common/format-time #t "2026-12-01T10:15:30")))))

(deftest ^:parallel capped-lines-test
  (testing "lines over the cap end with a count of the rest"
    (is (= ["a" "b" "(2 more tables)"] (doctor.common/capped-lines ["a" "b" "c" "d"] 2 "tables"))))
  (testing "lines within the cap stay as they are"
    (is (= ["a" "b"] (doctor.common/capped-lines ["a" "b"] 2 "tables")))))

(deftest ^:parallel candidate-lines-test
  (testing "the first matches, then a line when more match, then how to call again"
    (let [lines (doctor.common/candidate-lines "Things that match:" (mapv #(str "id " %) (range 12))
                                               "Call again with the id.")]
      (is (= "Things that match:" (first lines)))
      (is (= doctor.common/max-candidates (count (filter #(str/starts-with? % "- ") lines))))
      (is (= ["More than 10 match." "Call again with the id."] (take-last 2 lines)))))
  (testing "no line about more when all are listed"
    (is (= ["T:" "- 1" "- 2" "Again."] (doctor.common/candidate-lines "T:" ["1" "2"] "Again.")))))

(deftest ^:parallel more-line-test
  (is (= "(3 more filters)" (doctor.common/more-line 13 10 "filters")))
  (is (nil? (doctor.common/more-line 10 10 "filters"))))

(deftest ^:parallel qualified-name-test
  (is (= "\"PUBLIC\".\"ORDERS\"" (doctor.common/qualified-name "PUBLIC" "ORDERS")))
  (is (= "\"PUBLIC\".\"ORDERS\".\"ID\"" (doctor.common/qualified-name "PUBLIC" "ORDERS" "ID")))
  (testing "a table with no schema"
    (is (= "\"ORDERS\"" (doctor.common/qualified-name nil "ORDERS"))))
  (testing "a name cannot add a line or close its quotes"
    (is (= "\"a\\nb\".\"c\\\"d\"" (doctor.common/qualified-name "a\nb" "c\"d")))))

(deftest ^:parallel database-label-test
  (testing "a destination database of database routing is named by its id only"
    (is (= "a destination database of database routing (id 5, router database id 2)"
           (doctor.common/database-label {:id 5 :name "tenant-secret" :router_database_id 2}))))
  (is (= "Sales (id 2)" (doctor.common/database-label {:id 2 :name "Sales"}))))
