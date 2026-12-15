(ns build.bundled-docs-test
  (:require
   [build.bundled-docs :as bundled-docs]
   [clojure.java.io :as io]
   [clojure.test :refer :all])
  (:import
   (java.io File)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(set! *warn-on-reflection* true)

(deftest ^:parallel ee-jar-gets-the-repo-docs-test
  (let [files (bundled-docs/jar-files :ee)]
    (testing "the EE jar gets each Markdown file of docs/, under bundled-docs/"
      (is (< 100 (count files)))
      (is (every? (fn [[path ^File file]]
                    (and (re-matches #"bundled-docs/.+\.md" path)
                         (.isFile file)))
                  files))
      ;; A doctor skill lists this page, so `docs/util/check-links.sh src` fails the docs PR that moves it.
      (is (some #(= "bundled-docs/troubleshooting-guide/sync-fingerprint-scan.md" (first %)) files)))))

(deftest ^:parallel other-editions-get-no-docs-test
  (is (empty? (bundled-docs/jar-files :oss))))

(deftest path-with-space-test
  (testing "a docs folder whose path has a space and a non-ASCII character"
    (let [root (str (Files/createTempDirectory "bundled docs ü " (make-array FileAttribute 0)))
          docs (io/file root "docs")]
      (try
        (io/make-parents (io/file docs "sub" "b.md"))
        (spit (io/file docs "a.md") "# A")
        (spit (io/file docs "sub" "b.md") "# B")
        (spit (io/file docs "c.txt") "not a doc")
        (with-redefs-fn {#'bundled-docs/source-dir (str docs)}
          (fn []
            (is (= #{"bundled-docs/a.md" "bundled-docs/sub/b.md"}
                   (set (map first (bundled-docs/jar-files :ee)))))))
        (finally
          (doseq [^File f (reverse (file-seq (io/file root)))]
            (.delete f)))))))
