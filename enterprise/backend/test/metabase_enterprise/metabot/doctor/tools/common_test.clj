(ns metabase-enterprise.metabot.doctor.tools.common-test
  (:require
   [clojure.set :as set]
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

(deftest ^:parallel url-secrets-test
  (testing "the user info of a webhook URL is a secret as written and decoded, also with an underscore in the host"
    (is (= ["http://u:p%40ss@alert_receiver:9000/hook" "u:p%40ss" "u:p@ss"]
           (#'doctor.common/url-secrets "http://u:p%40ss@alert_receiver:9000/hook"))))
  (testing "a URL with a bad escape, which the webhook send also refuses, is the only secret"
    (is (= ["http://u:p%zz@hooks.example.com"]
           (#'doctor.common/url-secrets "http://u:p%zz@hooks.example.com"))))
  (testing "a URL with no user info is the only secret"
    (is (= ["https://hooks.example.com/T0K3N"] (#'doctor.common/url-secrets "https://hooks.example.com/T0K3N")))))

(deftest ^:parallel auth-info-values-test
  (testing "the strings and the numbers of a webhook auth info are secrets, also in a nested map or a list"
    (is (= #{"Bearer s3cret" "Bearer+s3cret" "987654321" "n3sted-s3cret" "l1st-s3cret"}
           (set (#'doctor.common/auth-info-values {"Authorization" "Bearer s3cret"
                                                   "token"         987654321
                                                   "creds"         {"secret" "n3sted-s3cret" "on" true}
                                                   "keys"          ["l1st-s3cret" nil]})))))
  (testing "a value that the send puts URL-encoded in a query param is also a secret in that form"
    (is (= ["Zk9+aB/cD=" "Zk9%2BaB%2FcD%3D"] (#'doctor.common/auth-info-values {"api_key" "Zk9+aB/cD="})))))

(deftest secret-values-test
  (testing "the SMTP credentials, also those of the Cloud SMTP server, and the URL, user info and auth values of a webhook"
    (mt/with-premium-features #{:cloud-custom-smtp}
      (mt/with-temporary-setting-values [email-smtp-username          "smtp-us3r"
                                         email-smtp-password          "smtp-pa55"
                                         email-smtp-username-override "cloud-us3r"
                                         email-smtp-password-override "cloud-pa55"]
        (mt/with-temp [:model/Channel _ {:name    "Heron hook"
                                         :type    :channel/http
                                         :details {:url         "https://u:p%40ss@hooks.example.com/T0K3N"
                                                   :auth-method "query-param"
                                                   :auth-info   {"creds" {"api_key" "n3sted key"}}}}]
          (is (set/subset? #{"smtp-us3r" "smtp-pa55" "cloud-us3r" "cloud-pa55"
                             "https://u:p%40ss@hooks.example.com/T0K3N" "u:p%40ss" "u:p@ss" "n3sted key" "n3sted+key"}
                           (set (doctor.common/secret-values)))))))))
