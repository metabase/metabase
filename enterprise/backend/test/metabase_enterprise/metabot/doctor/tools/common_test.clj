(ns metabase-enterprise.metabot.doctor.tools.common-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.metabot.doctor.redact :as redact]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase.test :as mt]
   [metabase.util.string :as u.str]))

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

(deftest error-text-redacts-the-whole-error-first-test
  (testing "the redaction gets the error as it is, before the lines are joined and the text is cut"
    (let [error (str "connect failed\n" (apply str (repeat 600 "e")) "\npassword=split")
          seen  (atom nil)]
      (mt/with-dynamic-fn-redefs [redact/redact (fn [s] (reset! seen s) (str s))]
        (doctor.common/error-text error))
      (is (= error @seen)))))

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

(defn- redact
  "`text` as the function of [[doctor.common/redactor]] for `values` gives it."
  [text values]
  ((doctor.common/redactor values) text))

(deftest ^:parallel redactor-test
  (testing "each value is replaced, ignoring case, the longest first"
    (is (= "connect to [redacted] at [redacted] failed"
           (redact "connect to SMTP.example.com at https://h.example.com/T0K failed"
                   ["smtp.example.com" "h.example.com" "https://h.example.com/T0K"]))))
  (testing "of two values with the same start, the longer one is replaced whole"
    (is (= "user [redacted] refused" (redact "user admin123 refused" ["admin" "admin123"])))
    (is (= "user [redacted] refused" (redact "user admin123 refused" ["admin123" "admin"]))))
  (testing "nil and blank values are skipped"
    (is (= "a b" (redact "a b" [nil "" "  "])))
    (is (= "a b" (redact "a b" nil)))))

(deftest ^:parallel redactor-one-pass-test
  (testing "a shorter value does not match inside an earlier [redacted]"
    (is (= "login [redacted] refused" (redact "login secret-password refused" ["secret-password" "red"]))))
  (testing "a value is trimmed, and it also matches a part of a word"
    (is (= "[redacted]istrator" (redact "administrator" [" admin "])))))

(deftest ^:parallel redactor-overlapping-values-test
  (testing "no part of a value stays when it overlaps with another value"
    (is (= "login [redacted] refused" (redact "login admin-secret-pw refused" ["admin" "min-secret-pw"])))
    (is (= "login [redacted] refused" (redact "login abcdefgh refused" ["abcd" "cdef" "efgh"]))))
  (testing "a value that overlaps with itself is replaced whole"
    (is (= "key [redacted] refused" (redact "key abababa refused" ["ababa"]))))
  (testing "two values next to each other are replaced one by one"
    (is (= "login [redacted][redacted]" (redact "login bobS3CRET" ["bob" "s3cret"])))))

(deftest ^:parallel redactor-non-ascii-case-test
  (testing "a match ignores the case of letters outside ASCII too"
    (is (= "login [redacted] refused" (redact "login JÖRG refused" ["jörg"])))
    (is (= "login [redacted] refused" (redact "login JÖRG-secret refused" ["jörg" "rg-secret"])))
    (is (= "login [redacted]..." (redact "login JÖRG-SEC..." ["jörg-secret"])))))

(deftest ^:parallel redactor-value-across-the-cut-test
  (testing "a whole value that the start of another value at the cut overlaps is replaced whole"
    (let [url "https://prod:pw@hooks.example.com/SECRET/prod"]
      (is (= "[redacted]..." (redact (str url ":...") [url "prod:pw"]))))
    (is (= "login [redacted]..." (redact "login admin-secret-p..." ["admin" "min-secret-pw"]))))
  (testing "a value that holds the `...` is replaced whole"
    (is (= "login [redacted]" (redact "login s3cret..." ["s3cret..."])))))

(deftest ^:parallel redactor-cut-text-test
  (testing "at the end of a text cut with `...`, the start of a value is replaced"
    (is (= "connect to [redacted]..." (redact "connect to hooks.exa..." ["hooks.example.com"]))))
  (testing "a start of fewer than 4 characters stays"
    (is (= "connect to hoo..." (redact "connect to hoo..." ["hooks.example.com"]))))
  (testing "a text that is not cut keeps the start of a value"
    (is (= "connect to hooks.exa" (redact "connect to hooks.exa" ["hooks.example.com"]))))
  (testing "the start of a cut URL is replaced also when its user info is a value too"
    (let [url "https://bob:hunter2pass@hooks.example.com/services/T000/B000/SECRETTOKENVALUE123456"]
      (is (= "Invalid webhook URL: [redacted]..."
             (redact (u.str/elide (str "Invalid webhook URL: " url) 80) [url "bob:hunter2pass"])))))
  (testing "a whole value before the `...` is replaced, and a value earlier in the text too"
    (is (= "user [redacted] token [redacted]..." (redact "user Bob token S3CRET-T0KEN..." ["bob" "s3cret-t0ken"]))))
  (testing "a long value that is cut is replaced"
    (let [token (apply str (repeat 1000 "aB3+/="))]
      (is (= "token [redacted]..." (redact (str "token " (subs token 0 4000) "...") [token]))))))

(deftest ^:parallel capped-lines-test
  (testing "lines over the cap end with a count of the rest"
    (is (= ["a" "b" "(2 more tables)"] (doctor.common/capped-lines ["a" "b" "c" "d"] 2 "tables"))))
  (testing "lines within the cap stay as they are"
    (is (= ["a" "b"] (doctor.common/capped-lines ["a" "b"] 2 "tables")))))

(deftest ^:parallel one-line-test
  (testing "a name with line breaks reads on one line, cut to the longest name"
    (is (= "a b c" (doctor.common/one-line "a\n b\tc ")))
    (is (= 100 (count (doctor.common/one-line (apply str (repeat 300 "x"))))))))

(deftest ^:parallel one-line-has-no-unicode-line-break-test
  (testing "the Unicode line and paragraph separators and the next-line character are line breaks too"
    (is (= "a b c d" (doctor.common/one-line "a b c\u0085d")))
    (is (= "a b" (doctor.common/error-text "a b")))))

(deftest ^:parallel quoted-test
  (is (= "\"Sales team\" (id 7)" (doctor.common/quoted "Sales\nteam" 7)))
  (is (= "\"Region\" (id a b)" (doctor.common/quoted "Region" "a b"))))

(deftest ^:parallel candidate-lines-test
  (testing "the first rows, then a line when more match, then how to call again"
    (let [rows  (mapv (fn [i] {:id i}) (range 12))
          lines (doctor.common/candidate-lines "Things that match:" rows #(str "id " (:id %)) "Call again with the id.")]
      (is (= "Things that match:" (first lines)))
      (is (= doctor.common/max-candidates (count (filter #(str/starts-with? % "- ") lines))))
      (is (= ["More than 10 match." "Call again with the id."] (take-last 2 lines)))))
  (testing "no line about more when all are listed"
    (is (= ["T:" "- 1" "- 2" "Again."] (doctor.common/candidate-lines "T:" [{:id 1} {:id 2}] #(str (:id %)) "Again.")))))

(deftest ^:parallel more-line-test
  (is (= "(3 more filters)" (doctor.common/more-line 13 10 "filters")))
  (is (nil? (doctor.common/more-line 10 10 "filters"))))

(deftest ^:parallel qualified-name-test
  (is (= "PUBLIC.ORDERS" (doctor.common/qualified-name "PUBLIC" "ORDERS")))
  (is (= "ORDERS" (doctor.common/qualified-name nil "ORDERS")))
  (is (= "a b.c d" (doctor.common/qualified-name "a\nb" "c d"))))
