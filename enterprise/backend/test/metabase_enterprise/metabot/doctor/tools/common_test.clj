(ns metabase-enterprise.metabot.doctor.tools.common-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]))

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
