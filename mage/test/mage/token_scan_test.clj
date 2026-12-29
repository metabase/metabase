(ns mage.token-scan-test
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [mage.token-scan :as token-scan]
   [mage.util :as u]))

(deftest token-scan-test-no-tokens
  (is (= {:total-matches 0, :files-with-matches 0}
         (-> (token-scan/run-scan {:arguments [] :options {:all-files true}})
             (select-keys [:total-matches :files-with-matches])))))

(def token-like-comment (str ";;" (apply str (repeat 100 \a)) "\n"))
(def sample-file-path
  (str u/project-root-directory "/" "mage/test/mage/token_scan_test_example.clj"))

(deftest token-scan-finds-error
  (try
    (spit sample-file-path
          ;; add comment to the bottom of this file:
          token-like-comment
          :append true)
    (try (token-scan/run-scan {:arguments [sample-file-path]})
         (catch Exception e
           (is (= {:total-files 1, :files-with-matches 1, :total-matches 1} (:outcome (ex-data e))))))
    (finally
      (fs/delete sample-file-path))))

(deftest token-scan-finds-errors
  ;; Append the token-like comment to the bottom of this file 10 times:
  (dotimes [_ 10]
    (spit sample-file-path
          token-like-comment
          :append true))
  (try (token-scan/run-scan {:arguments [sample-file-path]})
       (catch Exception e
         (is (= {:total-files 1
                 :files-with-matches 1
                 :total-matches 10} (:outcome (ex-data e)))
             "should have 10 matches, in this file, one for each token-like-comment"))
       (finally
         (fs/delete sample-file-path))))

(deftest blacklisted-extensions-skipped-test
  (let [png-path (str u/project-root-directory "/" "test-token-scan.png")]
    (try
      ;; Write a token-like string into a .png file; it must be skipped, not scanned.
      (spit png-path token-like-comment)
      (is (= {:total-files 0, :files-with-matches 0, :total-matches 0}
             (-> (token-scan/run-scan {:arguments [png-path] :options {}})
                 (select-keys [:total-files :files-with-matches :total-matches])))
          "blacklisted file extensions (e.g. .png) should be skipped entirely")
      (finally
        (fs/delete png-path)))))

(deftest missing-file-test
  (try
    (token-scan/run-scan {:arguments ["some-missing-file.txt"]})
    (catch Exception e
      (is (= "Missing file: some-missing-file.txt" (ex-message e))
          "should have an error message missing file errors")
      (is (= 1 (:babashka/exit (ex-data e))))))
  (try
    (token-scan/run-scan {:arguments ["bb.edn" "some-missing-file.txt"]})
    (catch Exception e
      (is (= "Missing file: some-missing-file.txt" (ex-message e))
          "should have an error message missing file errors")
      (is (= 1 (:babashka/exit (ex-data e)))))))

(deftest every-pattern-finds-its-token-test
  (testing "the `:literals` that decide whether to search a file occur in every kind of token"
    ;; Built from pieces so that this file doesn't trip the scanner.
    (doseq [[pattern-name tokens] {"Airgap Token"    [(str "airgap_" (apply str (repeat 400 "x")))]
                                   "Hash/Dev Token"  [(str "mb_dev_" (apply str (repeat 57 "a")))
                                                      (str "\\b" (apply str (repeat 64 "a")) "\\b")]
                                   "OpenAI API Key"  [(str "sk-" (apply str (repeat 43 "a")))]
                                   "JWT Token"       [(str "eyJ" (str/join "." (repeat 3 "aaaaaaaaaa")))]
                                   "JWE Token"       [(str "eyJ" (apply str (repeat 400 "a")))]
                                   "GitHub Token"    (for [kind "pousr"]
                                                       (str "gh" kind "_" (apply str (repeat 36 "a"))))
                                   "Slack Bot Token" [(str "xoxb-" "1-2-a")]
                                   "AWS Access Key"  [(str "AKIA" (apply str (repeat 16 "A")))]}
            token                 tokens]
      (fs/with-temp-dir [dir {}]
        (let [file (str (fs/file dir "x.txt"))]
          (spit file (str "first\r\nx " token " y\n"))
          (is (= [[pattern-name 2]]
                 (map (juxt :pattern-name :line-number)
                      (:matches (#'token-scan/scan-file @#'token-scan/token-patterns file))))))))
    (is (= 8 (count @#'token-scan/token-patterns)) "add new patterns to this test")))
