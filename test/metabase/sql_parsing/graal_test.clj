(ns metabase.sql-parsing.graal-test
  "Regression for https://github.com/metabase/metabase/issues/73541.

  GraalVM's bundled polyglot `FileSystem` wrapper routes `newByteChannel` through
  `provider.newFileChannel`, which forces JDK ZipFileSystem to extract deflated entries to a temp file
  beside the jar — fails when that directory isn't writable (non-root in a Kubernetes pod).
  The fix in `metabase.sql-parsing.graal/nio-polyglot-fs` overrides `newByteChannel` to call
  `Files/newByteChannel`, which returns an in-memory `ByteArrayChannel` for compressed entries."
  (:require
   [clojure.test :refer :all]
   [metabase.analytics-interface.core :as analytics-interface]
   [metabase.analytics.prometheus-test :as prometheus-test]
   [metabase.sql-parsing.core :as sql-parsing]
   [metabase.sql-parsing.graal :as graal]
   [metabase.test :as mt]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [metabase.util.files :as u.files])
  (:import
   (java.io FileOutputStream)
   (java.nio.channels FileChannel)
   (java.nio.file Files StandardOpenOption)
   (java.nio.file.attribute FileAttribute)
   (java.util EnumSet)
   (java.util.concurrent TimeoutException)
   (java.util.zip ZipEntry ZipOutputStream)
   (org.graalvm.polyglot.io FileSystem)))

(set! *warn-on-reflection* true)

(deftest ^:parallel new-byte-channel-returns-in-memory-channel-test
  (testing "newByteChannel on a compressed zip entry returns an in-memory channel rather than extracting
            to a temp file beside the jar. With the stock GraalVM wrapper, the channel is a `FileChannel`
            backed by temp-file extraction — that path fails when the jar's parent dir isn't writable."
    (let [zip-file (Files/createTempFile "metabase-fs-repro" ".zip" (make-array FileAttribute 0))]
      (try
        ;; Write a DEFLATE-compressed zip entry — the case that triggered the bug; STORED entries don't
        ;; need temp extraction.
        (with-open [zos (ZipOutputStream. (FileOutputStream. (str zip-file)))]
          (.setLevel zos java.util.zip.Deflater/DEFAULT_COMPRESSION)
          (let [entry (ZipEntry. "/python-sources/sql_tools.py")]
            (.setMethod entry ZipEntry/DEFLATED)
            (.putNextEntry zos entry)
            (.write zos (.getBytes "print('hello')\n" "UTF-8"))
            (.closeEntry zos)))
        (with-open [^java.nio.file.FileSystem nio-fs (u.files/nio-fs (str zip-file))]
          (let [^FileSystem polyfs (#'graal/read-only-polyglot-fs nio-fs)
                path               (.parsePath polyfs "/python-sources/sql_tools.py")]
            (with-open [ch (.newByteChannel polyfs path
                                            (EnumSet/of StandardOpenOption/READ)
                                            (make-array FileAttribute 0))]
              (is (not (instance? FileChannel ch))
                  "Channel must not be a FileChannel — that implies temp-file extraction beside the jar."))))
        (finally
          (Files/deleteIfExists zip-file))))))

(deftest timeout-surfaces-even-when-metric-inc-fails-test
  ;; This test is about the GraalPy timeout and its metric. The Java backend has its own timeout, which
  ;; `metabase.sql-parsing.sqlglot-java-test/slow-call-times-out-test` tests. So this test always runs on the GraalPy
  ;; parser, whichever backend the setting selects.
  (testing (str "A fired GraalPy Python-call timeout still surfaces as TimeoutException from the API even if "
                "the timeout-metric bump throws — a misconfigured analytics registry must not shadow "
                "the timeout (#77084).")
    (dynamic-redefs/with-dynamic-fn-redefs [;; force the timeout branch of do-with-python-context without waiting 30s
                                            graal/with-timeout* (fn [_ _] :metabase.sql-parsing.graal/timeout)
                                            ;; poison only the timeout metric; leave the acquisition inc! alone
                                            analytics-interface/inc! (fn [k & _]
                                                                       (when (= k :metabase-sql-parsing/context-timeouts)
                                                                         (throw (Exception. "boom"))))]
      (is (thrown? TimeoutException
                   (sql-parsing/referenced-tables (sql-parsing/parser :sqlglot) "postgres" "SELECT 1"))))))

(deftest timeout-comes-from-setting-test
  (testing "Python calls run under the timeout set by MB_SQL_PARSING_TIMEOUT_MS."
    (let [timeout-ms (atom nil)]
      (mt/with-temp-env-var-value! [mb-sql-parsing-timeout-ms 1234]
        (dynamic-redefs/with-dynamic-fn-redefs [graal/with-timeout* (fn [ms _]
                                                                      (reset! timeout-ms ms)
                                                                      :metabase.sql-parsing.graal/timeout)]
          (is (thrown-with-msg? TimeoutException #"after 1234ms"
                                (sql-parsing/referenced-tables (sql-parsing/parser :sqlglot) "postgres" "SELECT 1")))))
      (is (= 1234 @timeout-ms)))))

(deftest ^:parallel deeply-nested-query-parses-test
  (testing "A query nested 100 parentheses deep parses. Interpreted GraalPy spends a lot of Java stack per Python call,
            and on a thread with the JVM's default stack (1 MB on Linux x86-64, 2 MB on macOS arm64) this parse fails
            with a RecursionError."
    (let [depth 100
          sql   (str "SELECT " (apply str (repeat depth "(")) "id" (apply str (repeat depth ")")) " FROM people")]
      (is (= [[nil nil "people"]]
             (sql-parsing/referenced-tables (sql-parsing/parser :sqlglot) "postgres" sql))))))

(deftest destroying-context-counts-disposal-test
  (testing "Disposing a pooled Python context increments the disposal counter (#87247)."
    (mt/with-prometheus-system! [_ system]
      (#'graal/destroy-context! (#'graal/generate-context!))
      (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-sql-parsing/context-disposals-expired))))))

(deftest expected-sqlglot-version-test
  (testing "Sqlglot version is properly parsed from pyproject.toml"
    (let [version (graal/expected-sqlglot-version)]
      (is (string? version))
      (is (re-matches #"\d+\.\d+\.\d+" version)))))

(deftest destroying-context-releases-engine-when-metric-inc-fails-test
  (testing "A failing disposal-metric bump must not leak the context or its engine ref."
    (let [engine-refs #(:refs @@#'graal/shared-engine 0)
          refs-before (engine-refs)
          ctx         (#'graal/generate-context!)]
      (dynamic-redefs/with-dynamic-fn-redefs [analytics-interface/inc! (fn [k & _]
                                                                         (when (= k :metabase-sql-parsing/context-disposals-expired)
                                                                           (throw (Exception. "boom"))))]
        (try (#'graal/destroy-context! ctx) (catch Exception _)))
      (is (= refs-before (engine-refs))))))
