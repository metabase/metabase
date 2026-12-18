(ns metabase.util.yaml-test
  (:require
   [clojure.test :refer :all]
   [metabase.util.yaml :as yaml])
  (:import
   (java.io File StringReader)))

(set! *warn-on-reflection* true)

(defn- nested-structure
  "Builds a value nested `depth` levels deep, e.g. `(nested-structure 3)` => `[[[\"leaf\"]]]`.

  This mimics the deeply nested YAML produced by serializing MBQL expressions with many nested
  function calls (see #71257 / UXW-3770)."
  [depth]
  (-> (iterate vector "leaf")
      (nth depth)))

(deftest ^:parallel split-frontmatter-test
  (testing "a leading block between two `---` lines is the frontmatter"
    (is (= ["title: A\nsummary: B" "# A\n\nText."]
           (yaml/split-frontmatter "---\ntitle: A\nsummary: B\n---\n# A\n\nText.")))
    (is (= ["title: A" ""] (yaml/split-frontmatter "---\ntitle: A\n---")))
    (is (= ["title: A\r\nsummary: B" "# A\r\n"] (yaml/split-frontmatter "---\r\ntitle: A\r\nsummary: B\r\n---\r\n# A\r\n"))
        "CRLF line ends"))
  (testing "the frontmatter ends at the first line that is only `---`"
    (is (= ["a: 1\n---x: 2" "body\n---\nmore"]
           (yaml/split-frontmatter "---\na: 1\n---x: 2\n---\nbody\n---\nmore"))))
  (testing "no frontmatter: nil, and the body is the whole text"
    (doseq [text ["# A\n\nText." "----\na: 1\n---\nbody" "---x\na: 1\n---\nbody" "---\na: 1\nno close" ""]]
      (is (= [nil text] (yaml/split-frontmatter text)) (pr-str text)))))

(deftest ^:parallel parse-string-allows-deep-nesting-test
  (testing "parse-string allows nesting deeper than SnakeYAML's default limit of 50 (#71257)"
    (let [deep (nested-structure 500)]
      (is (= deep
             (-> deep yaml/generate-string yaml/parse-string))
          "deeply nested YAML that Metabase can generate must round-trip back through parse-string")))
  (testing "callers may still tighten the nesting limit via :nesting-depth-limit"
    (is (thrown-with-msg? Exception #"Nesting Depth exceeded"
                          (-> (nested-structure 500)
                              yaml/generate-string
                              (yaml/parse-string :nesting-depth-limit 10))))))

(deftest ^:parallel from-file-allows-deep-nesting-test
  (testing "from-file allows nesting deeper than SnakeYAML's default limit (this is the serdes import path)"
    (let [deep      (nested-structure 500)
          ^File tmp (File/createTempFile "deep-yaml" ".yaml")]
      (try
        (spit tmp (yaml/generate-string deep))
        (is (= deep (yaml/from-file tmp)))
        (finally
          (.delete tmp))))))

(deftest ^:parallel parse-stream-allows-deep-nesting-test
  (testing "parse-stream allows nesting deeper than SnakeYAML's default limit"
    (let [deep (nested-structure 500)
          s    (yaml/generate-string deep)]
      (with-open [r (StringReader. s)]
        (is (= deep (yaml/parse-stream r)))))))

(deftest ^:parallel from-file-allows-large-documents-test
  (testing "from-file reads documents larger than SnakeYAML's default code point limit, like settings with images"
    (let [settings  {:login-page-illustration-custom (str "data:image/jpeg;base64," (apply str (repeat 4000000 \A)))}
          ^File tmp (File/createTempFile "large-yaml" ".yaml")]
      (try
        (spit tmp (yaml/generate-string settings))
        (is (= settings (yaml/from-file tmp)))
        (finally
          (.delete tmp))))))
