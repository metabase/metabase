(ns metabase-enterprise.metabot.doctor.tools.docs-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.metabot.doctor.docs-test :as docs-test]
   [metabase-enterprise.metabot.doctor.tools.docs :as doctor.tools.docs]
   [metabase.metabot.tools.core :as tools.core]))

(defn- search-output [& queries]
  (:output (tools.core/call doctor.tools.docs/search-docs-tool {:queries (vec queries)} nil)))

(defn- read-output [& paths]
  (:output (tools.core/call doctor.tools.docs/read-doc-tool {:paths (vec paths)} nil)))

(defn- doc-element [path text]
  (str "<doc path=\"" path "\">\n" text "\n</doc>"))

(deftest ^:parallel search-docs-test
  (docs-test/with-docs docs-test/fixture-pages
    (fn []
      (testing "each hit names its section as path#anchor, with the page title, the heading and a matching line"
        (is (str/includes? (search-output "sync schedule")
                           (str "- troubleshooting-guide/sync.md#sync-schedule: Troubleshooting syncs > Sync schedule\n"
                                "  match: Change the sync schedule of a database."))))
      (testing "the header says what a hit with no anchor is"
        (is (str/includes? (search-output "sync schedule") "A hit with no #anchor matched the text before")))
      (testing "the text before the first section has no anchor and no heading"
        (is (str/includes? (search-output "intro") "- troubleshooting-guide/sync.md: Troubleshooting syncs\n")))
      (testing "one query gives one block, in the form of several queries"
        (is (str/includes? (search-output "sync schedule") "for it.\n\nQuery \"sync schedule\":\n- ")))
      (testing "the same query twice is one query"
        (is (= (search-output "sync schedule") (search-output "sync schedule" " sync schedule ")))))))

(deftest ^:parallel search-docs-several-queries-test
  (docs-test/with-docs docs-test/fixture-pages
    (fn []
      (let [out (search-output "sync schedule" "custom expressions" "zebra" "schedule sync")]
        (testing "each query gets its own block, in the order of the queries"
          (is (str/starts-with? out "Sections that match, best first."))
          (is (< (str/index-of out "Query \"sync schedule\":\n")
                 (str/index-of out "Query \"custom expressions\":\n")
                 (str/index-of out "Query \"zebra\":\n")
                 (str/index-of out "Query \"schedule sync\":\n")))
          (is (str/includes? out (str "Query \"custom expressions\":\n"
                                      "- questions/filters.md#custom-expressions: Filters > Custom expressions"))))
        (testing "a query with no hit says so in its block"
          (is (str/includes? out "Query \"zebra\":\nNo section matched. Try fewer or other keywords.")))
        (testing "a section that an earlier query listed shows only its path#anchor"
          (is (str/includes? out "- troubleshooting-guide/sync.md#sync-schedule (listed above)")))))))

(deftest ^:parallel search-docs-declarations-test
  (testing "the model is offered the batched form, which takes several queries"
    (let [published (tools.core/validate-tool! doctor.tools.docs/search-docs-tool)]
      (is (= "search_docs" (:name published)))
      (is (str/includes? (:description published) "Put all the searches that you need now in one call."))
      (is (= :queries (first (nth (:args published) 2)))))))

(deftest ^:parallel search-docs-single-form-test
  (docs-test/with-docs docs-test/fixture-pages
    (fn []
      (testing "the single form searches one query, and keeps its hits for the batched output"
        (let [{:keys [output structured-output]}
              (tools.core/handle doctor.tools.docs/search-docs-tool {:query "sync schedule"} nil)]
          (is (str/includes? output "Query \"sync schedule\":\n- troubleshooting-guide/sync.md#sync-schedule: "))
          (is (= "troubleshooting-guide/sync.md" (:path (first structured-output))))))
      (testing "the batched output holds only the text, not the hits"
        (is (= #{:output} (set (keys (tools.core/call doctor.tools.docs/search-docs-tool
                                                      {:queries ["sync schedule" "filters"]} nil)))))))))

(defn- hit-count
  "The number of hits in the block of `query` in the search output `out`."
  [out query]
  (let [block (second (str/split out (re-pattern (str "Query \"" query "\":\n"))))]
    (count (filter #(str/starts-with? % "- ") (take-while (complement str/blank?) (str/split-lines block))))))

(deftest ^:parallel search-docs-hit-limits-test
  (testing "one query gets all the hits of the search (8), and each query of several gets 5"
    (docs-test/with-docs (into {} (for [i (range 6)]
                                    [(str "page-" i ".md")
                                     (str "# Page " i "\n\n## Alpha one\n\nAlpha.\n\n## Alpha two\n\nAlpha.")]))
      (fn []
        (is (= 8 (hit-count (search-output "alpha") "alpha")))
        (let [out (search-output "alpha" "alphas")]
          (is (= 5 (hit-count out "alpha")))
          (is (= 5 (hit-count out "alphas"))))))))

(deftest ^:parallel read-doc-test
  (docs-test/with-docs docs-test/fixture-pages
    (fn []
      (testing "a section with the URL to cite"
        (let [out (read-output "troubleshooting-guide/sync.md#sync-schedule")]
          (is (str/starts-with? out (str "<doc path=\"troubleshooting-guide/sync.md#sync-schedule\">\n"
                                         "Page: Troubleshooting syncs\nURL to cite: https://www.metabase.com/docs/")))
          (is (str/includes? out (str "/troubleshooting-guide/sync.html#sync-schedule\n\n"
                                      "> Database routing is only available on Pro and Enterprise plans.\n\n"
                                      "## Sync schedule\n")))))
      (testing "an anchor that the page does not have lists the sections"
        (is (= (doc-element "questions/filters.md#nope"
                            (str "The page \"Filters\" (questions/filters.md) has no section #nope.\n"
                                 "Sections of this page (read one with path#anchor):\n"
                                 "- custom-expressions: Custom expressions\n"
                                 "- reference-label: Reference label\n"
                                 "- empty-label: Empty label"))
               (read-output "questions/filters.md#nope"))))
      (testing "no page"
        (is (= (doc-element "questions/nope.md"
                            "No doc page at \"questions/nope.md\". Use a path that search_docs returned.")
               (read-output "questions/nope.md")))))))

(deftest ^:parallel read-doc-several-paths-test
  (docs-test/with-docs docs-test/fixture-pages
    (fn []
      (let [out (read-output "questions/filters.md#custom-expressions" "questions/nope.md"
                             " questions/filters.md#custom-expressions ")]
        (testing "each path gets its own element, in the order of the paths, and a repeated path is read once"
          (is (= 2 (count (re-seq #"<doc path=" out))))
          (is (< (str/index-of out "<doc path=\"questions/filters.md#custom-expressions\">\nPage: Filters\n")
                 (str/index-of out "<doc path=\"questions/nope.md\">\nNo doc page"))))))))

(deftest ^:parallel read-doc-declarations-test
  (testing "the model is offered the batched form, which takes several paths"
    (let [published (tools.core/validate-tool! doctor.tools.docs/read-doc-tool)]
      (is (= "read_doc" (:name published)))
      (is (str/includes? (:description published) "Put all the reads that you need now in one call."))
      (is (= :paths (first (nth (:args published) 2))))))
  (testing "the single form reads one path, and keeps its doc for the batched output"
    (docs-test/with-docs docs-test/fixture-pages
      (fn []
        (let [{:keys [output structured-output]}
              (tools.core/handle doctor.tools.docs/read-doc-tool {:path "questions/filters.md"} nil)]
          (is (str/starts-with? output "Page: Filters\n"))
          (is (= "questions/filters.md" (:path structured-output))))))))

(deftest ^:parallel read-doc-long-page-test
  (testing "a page longer than the limit is cut, and the output lists its sections"
    (docs-test/with-docs {"long.md" (str "# Long\n\n" (str/join (repeat 41000 "x")) "\n\n## Tail\n\nEnd.")}
      (fn []
        (let [out (read-output "long.md")]
          (is (str/includes? out "[The page is cut here, at 40000 characters.]\n"))
          (is (str/ends-with? out "- tail: Tail\n</doc>"))
          (is (not (str/includes? out "End."))))
        (testing "the section that the cut leaves out can still be read"
          (is (str/ends-with? (read-output "long.md#tail") "## Tail\n\nEnd.\n</doc>")))
        (testing "the paths of one call share the limit"
          (let [out (read-output "long.md" "long.md#tail")]
            (is (str/includes? out "[The page is cut here, at 20000 characters.]\n"))
            (is (str/includes? out "## Tail\n\nEnd.\n</doc>")))))))
  (testing "a section longer than the limit is cut, and the note names the section, not the page"
    (docs-test/with-docs {"long.md" (str "# Long\n\n## Big\n\n" (str/join (repeat 41000 "x")) "\n\n## Tail\n\nEnd.")}
      (fn []
        (let [out (read-output "long.md#big")]
          (is (str/includes? out "[The section #big is cut here, at 40000 characters."))
          (is (not (str/includes? out "The page is cut"))))))))

(deftest ^:parallel no-docs-test
  (docs-test/with-docs {}
    (fn []
      (is (= "The docs are not available on this instance." (search-output "sync")))
      (testing "a call with several queries says it once"
        (is (= "The docs are not available on this instance." (search-output "sync" "filters"))))
      (is (= "The docs are not available on this instance." (read-output "troubleshooting-guide/sync.md")))
      (is (= "The docs are not available on this instance."
             (read-output "troubleshooting-guide/sync.md" "questions/filters.md"))))))
