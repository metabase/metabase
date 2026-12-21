(ns metabase-enterprise.metabot.doctor.docs-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase-enterprise.metabot.doctor.docs :as doctor.docs]
   [metabase.config.core :as config]
   [metabase.global-system.mutable-component :as mc]
   [metabase.test :as mt])
  (:import
   (java.io File FileOutputStream)
   (java.net URL URLClassLoader)
   (java.nio.file Files OpenOption)
   (java.nio.file.attribute FileAttribute)
   (java.util.zip ZipEntry ZipOutputStream)))

(set! *warn-on-reflection* true)

(def fixture-pages
  "A small docs set with the shapes that the parser handles."
  {"troubleshooting-guide/sync.md"
   (str/join "\n" ["---"
                   "title: Troubleshooting syncs"
                   "---"
                   ""
                   "# Troubleshooting syncs"
                   ""
                   "Intro text about how Metabase syncs."
                   ""
                   "{% include plans-blockquote.html feature=\"Database routing\" %}"
                   ""
                   "## Sync schedule"
                   ""
                   "Change the sync schedule of a database."
                   ""
                   "### Hourly syncs"
                   ""
                   "Details of hourly syncs."
                   ""
                   "```"
                   "## Not a heading"
                   "```"
                   ""
                   "## Sync schedule"
                   ""
                   "A second section with the same heading."
                   ""
                   "## Explicit anchor {#custom-anchor}"
                   ""
                   "Text under an explicit anchor."])

   "questions/filters.md"
   (str/join "\n" ["---"
                   "title: \"Filters\""
                   "---"
                   ""
                   "# Filters"
                   ""
                   "## [Custom expressions](./expressions.md)"
                   ""
                   "Set `MB_DB_TYPE` before you use custom expressions in filters."
                   ""
                   "{% include plans-blockquote.html feature=\"Custom themes\" is_plural=true %}"
                   ""
                   "{% raw %}{{ value }}{% endraw %}"
                   ""
                   "## [Reference label][expressions-ref]"
                   ""
                   "## [Empty label][]"
                   ""
                   "[expressions-ref]: ./expressions.md"])

   "embedding/reference.md"
   (str/join "\n" ["# Embedding reference"
                   ""
                   "## Attributes"
                   ""
                   "{% include_file \"{{ dirname }}/eajs/snippets/Attributes.md\" snippet=\"properties\" %}"
                   ""
                   "## Kinds"
                   ""
                   "{% include_file \"{{ dirname }}/eajs/snippets/Kinds.md\" %}"
                   ""
                   "## Sample"
                   ""
                   "{% include_file \"{{ dirname }}/snippets/example.tsx\" snippet=\"example\" %}"
                   ""
                   "## Paid part"
                   ""
                   "{% include plans-blockquote.html feature=\"Paid part\" %}"
                   ""
                   "### Paid detail"
                   ""
                   "Details of the paid part."
                   ""
                   "### Sibling"
                   ""
                   "{% include plans-blockquote.html feature=\"Sibling\" %}"
                   ""
                   "### After sibling"
                   ""
                   "Text after the sibling."])

   "embedding/eajs/snippets/Attributes.md"
   (str/join "\n" ["Attributes of the component."
                   ""
                   "<!-- [<snippet properties>] -->"
                   ""
                   "| Property | Default |"
                   "| `read-only` | `true` |"
                   ""
                   "<!-- [<endsnippet properties>] -->"
                   ""
                   "<!-- [<snippet other>] -->"
                   "Other snippet."
                   "<!-- [<endsnippet other>] -->"])

   "embedding/eajs/snippets/Kinds.md"
   "---\ntitle: Kinds\n---\nThe kinds: `a`, `b`."

   "README.md"
   "# Metabase documentation\n\nWelcome to the docs."})

(defn with-docs
  "Run `thunk` with the doctor's docs index built from `pages`, a map of `{relative-path text}`."
  [pages thunk]
  (mc/with-bindings* {@#'doctor.docs/docs-component (#'doctor.docs/index-pages pages)} thunk))

(deftest ^:parallel sections-and-anchors-test
  (with-docs fixture-pages
    (fn []
      (testing "headings of level 2 and 3 outside code blocks start sections, with the anchors of the docs site"
        (is (= [["sync-schedule" "Sync schedule"]
                ["hourly-syncs" "Hourly syncs"]
                ["sync-schedule-1" "Sync schedule"]
                ["custom-anchor" "Explicit anchor"]]
               (:sections (doctor.docs/read-doc "troubleshooting-guide/sync.md")))))
      (testing "a heading that is a link, inline or by reference, gives the anchor of its text"
        (is (= [["custom-expressions" "Custom expressions"]
                ["reference-label" "Reference label"]
                ["empty-label" "Empty label"]]
               (:sections (doctor.docs/read-doc "questions/filters.md"))))
        (is (str/starts-with? (:text (doctor.docs/read-doc "questions/filters.md#reference-label"))
                              "## [Reference label][expressions-ref]"))))))

(deftest ^:parallel include-file-test
  (with-docs fixture-pages
    (fn []
      (testing "an include_file tag of a Markdown snippet adds the text between the snippet markers"
        (let [text (:text (doctor.docs/read-doc "embedding/reference.md#attributes"))]
          (is (str/includes? text "| `read-only` | `true` |"))
          (is (not (str/includes? text "Attributes of the component.")))
          (is (not (str/includes? text "Other snippet.")))
          (is (not (str/includes? text "<!--")))))
      (testing "an include_file tag with no snippet adds the whole file without its frontmatter"
        (let [text (:text (doctor.docs/read-doc "embedding/reference.md#kinds"))]
          (is (str/includes? text "The kinds: `a`, `b`."))
          (is (not (str/includes? text "title: Kinds")))))
      (testing "an include_file tag of a code sample goes away"
        (is (= "## Sample" (str/trim (:text (doctor.docs/read-doc "embedding/reference.md#sample"))))))
      (testing "a snippet is not a page"
        (is (nil? (doctor.docs/read-doc "embedding/eajs/snippets/Attributes.md")))
        (is (not-any? #(str/includes? (:path %) "snippets/") (doctor.docs/search "read only property"))))
      (testing "search finds the text of an included snippet in the page that includes it"
        (is (= ["embedding/reference.md" "attributes"]
               ((juxt :path :anchor) (first (doctor.docs/search "read-only")))))))))

(deftest ^:parallel section-plans-test
  (with-docs fixture-pages
    (fn []
      (testing "a section starts with the plans blockquote at the top of its page"
        (is (str/starts-with? (:text (doctor.docs/read-doc "troubleshooting-guide/sync.md#hourly-syncs"))
                              "> Database routing is only available on Pro and Enterprise plans.\n\n### Hourly syncs")))
      (testing "a subsection starts with the plans blockquote of the section that holds it"
        (is (str/starts-with? (:text (doctor.docs/read-doc "embedding/reference.md#paid-detail"))
                              "> Paid part is only available on Pro and Enterprise plans.\n\n### Paid detail")))
      (testing "the plans blockquote of a sibling section does not apply"
        (let [text (:text (doctor.docs/read-doc "embedding/reference.md#after-sibling"))]
          (is (str/starts-with? text "> Paid part is only available on Pro and Enterprise plans.\n\n### After sibling"))
          (is (not (str/includes? text "Sibling is only available")))))
      (testing "a section with no plans blockquote above it starts with its heading"
        (is (str/starts-with? (:text (doctor.docs/read-doc "embedding/reference.md#attributes")) "## Attributes"))))))

(deftest ^:parallel read-doc-test
  (with-docs fixture-pages
    (fn []
      (testing "a section holds its subsections, and stops at the next heading of its level"
        (let [{:keys [text url title]} (doctor.docs/read-doc "troubleshooting-guide/sync.md#sync-schedule")]
          (is (= "Troubleshooting syncs" title))
          (is (str/starts-with? text (str "> Database routing is only available on Pro and Enterprise plans.\n\n"
                                          "## Sync schedule")))
          (is (str/includes? text "Details of hourly syncs."))
          (is (str/includes? text "## Not a heading"))
          (is (not (str/includes? text "A second section")))
          (is (str/ends-with? url "/troubleshooting-guide/sync.html#sync-schedule"))))
      (testing "the whole page, without frontmatter, with the plans blockquote rendered and other Liquid tags removed"
        (let [{:keys [text url]} (doctor.docs/read-doc "troubleshooting-guide/sync.md")]
          (is (str/starts-with? text "\n# Troubleshooting syncs"))
          (is (str/includes? text "> Database routing is only available on Pro and Enterprise plans."))
          (is (str/ends-with? url "/troubleshooting-guide/sync.html")))
        (let [{:keys [text]} (doctor.docs/read-doc "questions/filters.md")]
          (is (str/includes? text "> Custom themes are only available on Pro and Enterprise plans."))
          (is (str/includes? text "{{ value }}"))
          (is (not (str/includes? text "{%")))))
      (testing "a path in the forms that a model or a link uses"
        (doseq [reference ["questions/filters"
                           "docs/questions/filters.md"
                           "/questions/filters.html"
                           " questions/filters.md "
                           "https://www.metabase.com/docs/latest/questions/filters.html"
                           "https://www.metabase.com/docs/v0.58/questions/filters.html"
                           "https://www.metabase.com/docs/latest/questions/filters.html?utm_source=product"
                           "/docs/latest/questions/filters.html"
                           "metabase.com/docs/v0.55/questions/filters.html"
                           "docs/v0.55/questions/filters"]]
          (is (= "questions/filters.md" (:path (doctor.docs/read-doc reference))) reference))
        (is (= "custom-expressions"
               (:anchor (doctor.docs/read-doc
                         "https://www.metabase.com/docs/latest/questions/filters.html#custom-expressions"))))
        (is (= "custom-expressions"
               (:anchor (doctor.docs/read-doc (str "https://www.metabase.com/docs/latest/questions/filters.html"
                                                   "?utm_source=x#custom-expressions"))))))
      (testing "README.md is the folder on the docs site"
        (is (= "README.md" (:path (doctor.docs/read-doc "/"))))
        (is (= "README.md" (:path (doctor.docs/read-doc "https://www.metabase.com/docs/latest/"))))
        (is (= "README.md" (:path (doctor.docs/read-doc "/docs/v0.55"))))
        (is (re-matches #"https://www\.metabase\.com/docs/[^/]+/" (:url (doctor.docs/read-doc "README.md")))))
      (testing "an anchor that the page does not have gives no text and lists the sections"
        (let [doc (doctor.docs/read-doc "questions/filters.md#nope")]
          (is (nil? (:text doc)))
          (is (str/ends-with? (:url doc) "/questions/filters.html"))
          (is (= "custom-expressions" (ffirst (:sections doc))))))
      (testing "no page"
        (is (nil? (doctor.docs/read-doc "questions/nope.md")))))))

(deftest ^:parallel search-test
  (with-docs fixture-pages
    (fn []
      (testing "the best section first, as path and anchor with its URL"
        (let [[hit] (doctor.docs/search "sync schedule")]
          (is (= {:path    "troubleshooting-guide/sync.md"
                  :anchor  "sync-schedule"
                  :title   "Troubleshooting syncs"
                  :heading "Sync schedule"
                  :snippet "Change the sync schedule of a database."}
                 (dissoc hit :url)))
          (is (str/ends-with? (:url hit) "/troubleshooting-guide/sync.html#sync-schedule"))))
      (testing "at most two sections of one page"
        (is (= 2 (count (filter #(= "troubleshooting-guide/sync.md" (:path %)) (doctor.docs/search "sync schedule"))))))
      (testing "a plural matches the singular"
        (is (= "sync-schedule" (:anchor (first (doctor.docs/search "schedules"))))))
      (testing "the other forms of a word match it"
        (is (= "troubleshooting-guide/sync.md" (:path (first (doctor.docs/search "syncing")))))
        (is (= "Change the sync schedule of a database." (:snippet (first (doctor.docs/search "scheduled syncing"))))))
      (testing "`embed` matches `embedding`, though Porter gives them different stems"
        (is (= "embedding/reference.md" (:path (first (doctor.docs/search "embed"))))))
      (testing "an environment variable is one word, and its parts are words too"
        (is (= ["questions/filters.md" "custom-expressions"]
               ((juxt :path :anchor) (first (doctor.docs/search "MB_DB_TYPE")))))
        (is (= ["questions/filters.md" "custom-expressions"]
               ((juxt :path :anchor) (first (doctor.docs/search "db type"))))))
      (testing "a query of stop words only, or of no known word, gives no hits"
        (is (empty? (doctor.docs/search "how do I")))
        (is (empty? (doctor.docs/search "zebra")))))))

(deftest ^:parallel search-ranking-test
  ;; Each pair of pages wins or loses on one weight of the score.
  (with-docs {"r/one.md"       "# Webhooks\n\nWebhooks send events."
              "r/two.md"       "# Other page\n\nWebhooks webhooks webhooks."
              "r/three.md"     "# Page three\n\n## Retention\n\nRetention text."
              "r/four.md"      "# Page four\n\nRetention retention retention."
              "alerts/five.md" "# Page five\n\nAlerts here."
              "r/six.md"       "# Page six\n\nAlerts alerts alerts alerts."
              "r/seven.md"     "# Page seven\n\nAlpha beta."
              "r/eight.md"     (str "# Page eight\n\n" (str/join " " (repeat 10 "alpha")))
              "r/nine.md"      (str "# Page nine\n\n" (str/join " " (repeat 30 "gamma")))
              "r/ten.md"       (str "# Page ten\n\n## Gamma\n\n" (str/join " " (repeat 4 "gamma")))}
    (fn []
      (testing "a term in the page title counts more than repeats in the text"
        (is (= "r/one.md" (:path (first (doctor.docs/search "webhooks"))))))
      (testing "a term in the heading counts more than repeats in the text"
        (is (= "r/three.md" (:path (first (doctor.docs/search "retention"))))))
      (testing "a term in the page path counts more than a few repeats in the text"
        (is (= "alerts/five.md" (:path (first (doctor.docs/search "alerts"))))))
      (testing "each matched term counts more than repeats of one term"
        (is (= "r/seven.md" (:path (first (doctor.docs/search "alpha beta"))))))
      (testing "the repeats of a term count up to 10"
        (is (= "r/ten.md" (:path (first (doctor.docs/search "gamma")))))))))

(deftest ^:parallel search-snippet-test
  (let [filler (str/join " " (repeat 60 "filler"))]
    (with-docs {"long.md" (str "# Long\n\n## Late\n\n" filler " the sync takes 100 kilobytes of text. " filler "\n\n"
                               "## Early\n\nKilobytes first. " filler)}
      (fn []
        (testing "a match far into a long line: the excerpt starts before the match, with … in front"
          (let [{:keys [snippet]} (first (doctor.docs/search "kilobytes late"))]
            (is (str/starts-with? snippet "…"))
            (is (str/includes? snippet "100 kilobytes of text"))
            (is (= 200 (count snippet)))))
        (testing "a match near the start of a long line: the excerpt is the start of the line"
          (let [{:keys [snippet]} (first (doctor.docs/search "kilobytes early"))]
            (is (str/starts-with? snippet "Kilobytes first. filler"))
            (is (= 200 (count snippet)))))))))

(deftest docs-version-tag-test
  (doseq [[tag expected] [["v1.64.3" "v0.64"]
                          ["v0.58.1" "v0.58"]
                          ["v1.67.0-SNAPSHOT" "latest"]
                          ["v1.67.0-beta" "v0.67"]
                          ["v1.67.0-beta-SNAPSHOT" "v0.67"]
                          ["v2.5.0" "latest"]
                          ["1.64.3" "latest"]
                          ["vLOCAL_DEV" "latest"]
                          [nil "latest"]]]
    (with-redefs [config/mb-version-info {:tag tag}]
      (is (= (str "https://www.metabase.com/docs/" expected "/questions/filters.html#custom-expressions")
             (doctor.docs/doc-url "questions/filters.md" "custom-expressions"))
          (str tag)))))

(deftest ^:parallel no-docs-test
  (with-docs {}
    (fn []
      (is (false? (doctor.docs/available?)))
      (is (empty? (doctor.docs/search "sync schedule")))
      (is (nil? (doctor.docs/read-doc "troubleshooting-guide/sync.md"))))))

(deftest ^:parallel repo-docs-test
  ;; Only the pages that a doctor skill lists: `docs/util/check-links.sh src` checks them on each PR, so a docs change
  ;; that moves one fails in its own PR. The fixtures above test the parser.
  (testing "from source, the doctor reads the repo's docs/"
    (is (doctor.docs/available?))
    (is (some? (:text (doctor.docs/read-doc "troubleshooting-guide/sync-fingerprint-scan.md"))))))

(deftest ^:parallel plans-blockquote-test
  (with-docs {"config.md"  (str/join "\n" ["# Config"
                                           ""
                                           (str "{% include plans-blockquote.html feature=\"Loading from a file\" "
                                                "self-hosted-only=\"true\" %}")
                                           ""
                                           "## Setup"
                                           ""
                                           "Steps."])
              "session.md" (str/join "\n" ["# Sessions"
                                           ""
                                           "{% include plans-blockquote.html feature=\"Session management\" %} "
                                           ""
                                           "## Revoke"
                                           ""
                                           "Steps."])}
    (fn []
      (testing "a self-hosted-only feature says so, also in its sections"
        (is (str/starts-with? (:text (doctor.docs/read-doc "config.md#setup"))
                              (str "> Loading from a file is only available on Pro and Enterprise plans "
                                   "(only on self-hosted plans).\n\n## Setup"))))
      (testing "a space after the tag does not hide the plans blockquote from its sections"
        (is (str/starts-with? (:text (doctor.docs/read-doc "session.md#revoke"))
                              (str "> Session management is only available on Pro and Enterprise plans.\n\n"
                                   "## Revoke")))))))

(deftest ^:parallel bad-frontmatter-test
  (testing "a page whose frontmatter is not valid YAML gets the title of its H1, and the other pages stay"
    (with-docs (assoc fixture-pages "bad.md" "---\ntitle: Foo: bar\n---\n# Bad page\n\n## Part\n\nText.")
      (fn []
        (is (= "Bad page" (:title (doctor.docs/read-doc "bad.md"))))
        (is (= "Filters" (:title (doctor.docs/read-doc "questions/filters.md"))))))))

(deftest ^:parallel level-1-heading-counts-for-anchors-test
  (testing "the level-1 heading has an id on the docs site, so a section with the same text gets `-1`"
    (with-docs {"data-app.md" (str/join "\n" ["# Embed a data app"
                                              ""
                                              "## Before you start"
                                              ""
                                              "## Embed a data app"
                                              ""
                                              "Embed it like this."])}
      (fn []
        (is (= [["before-you-start" "Before you start"] ["embed-a-data-app-1" "Embed a data app"]]
               (:sections (doctor.docs/read-doc "data-app.md"))))
        (is (= "## Embed a data app\n\nEmbed it like this."
               (:text (doctor.docs/read-doc "data-app.md#embed-a-data-app-1"))))
        (testing "the anchor of the level-1 heading names the top of the page, so it reads the whole page"
          (let [{:keys [text url]} (doctor.docs/read-doc "data-app.md#embed-a-data-app")]
            (is (str/starts-with? text "# Embed a data app\n\n## Before you start"))
            (is (str/ends-with? url "/data-app.html#embed-a-data-app"))))))))

(deftest ^:parallel relative-links-test
  (testing "relative links to pages, as `.md` or `.html`, become paths from the docs root, which read_doc accepts"
    (with-docs {"questions/start.md"
                (str/join "\n" ["# Start"
                                ""
                                "See [sync](../databases/sync.md#schedule), [filters](./filters.md),"
                                "[joins](joins.md), [labels][ref] and [sums](./sums.html#by-month)."
                                ""
                                "[ref]: ../questions/labels.md"
                                ""
                                "Kept: [site](https://www.metabase.com/x.md), [other](https://example.com/x.html),"
                                "[up](../../outside.md)."])}
      (fn []
        (is (= (str/join "\n" ["# Start"
                               ""
                               "See [sync](databases/sync.md#schedule), [filters](questions/filters.md),"
                               "[joins](questions/joins.md), [labels][ref] and [sums](questions/sums.html#by-month)."
                               ""
                               "[ref]: questions/labels.md"
                               ""
                               "Kept: [site](https://www.metabase.com/x.md), [other](https://example.com/x.html),"
                               "[up](../../outside.md)."])
               (:text (doctor.docs/read-doc "questions/start.md"))))))))

(deftest ^:parallel emphasis-heading-anchor-test
  (testing "emphasis marks in a heading are not in its anchor or its text, as on the docs site"
    (with-docs {"emphasis.md" (str/join "\n" ["# Emphasis"
                                              ""
                                              "## Messages _from_ embedded Metabase"
                                              ""
                                              "## People can see **rows** they're _not_ supposed to see"
                                              ""
                                              "## Set MB_DB_TYPE"])}
      (fn []
        (is (= [["messages-from-embedded-metabase" "Messages from embedded Metabase"]
                ["people-can-see-rows-theyre-not-supposed-to-see" "People can see rows they're not supposed to see"]
                ["set-mb_db_type" "Set MB_DB_TYPE"]]
               (:sections (doctor.docs/read-doc "emphasis.md"))))))))

(deftest ^:parallel heading-forms-test
  (testing "the heading forms of the docs get the anchors of the docs site (`bin/verify-doc-links` `headingIds`)"
    (with-docs {"forms.md" (str/join "\n" ["# Forms"
                                           ""
                                           "## Set `MB_DB_TYPE` first"
                                           ""
                                           "## Closing marks ##"
                                           ""
                                           "~~~"
                                           "## Not a heading"
                                           "~~~"
                                           ""
                                           "### South America (São Paulo) - `sa-east-1`"
                                           ""
                                           "18.228.120.123"
                                           ""
                                           "#### Deep heading"
                                           ""
                                           "Deep text."
                                           ""
                                           "###### Deepest"])}
      (fn []
        (is (= [["set-mb_db_type-first" "Set MB_DB_TYPE first"]
                ["closing-marks" "Closing marks"]
                ["south-america-são-paulo---sa-east-1" "South America (São Paulo) - sa-east-1"]
                ["deep-heading" "Deep heading"]
                ["deepest" "Deepest"]]
               (:sections (doctor.docs/read-doc "forms.md"))))
        (testing "a section of level 4 can be read, and the section that holds it holds its text"
          (is (= "#### Deep heading\n\nDeep text.\n\n###### Deepest" (:text (doctor.docs/read-doc "forms.md#deep-heading"))))
          (is (str/includes? (:text (doctor.docs/read-doc "forms.md#closing-marks")) "Deep text.")))
        (testing "a percent-encoded anchor, as in a copied URL, is decoded"
          (is (str/includes? (:text (doctor.docs/read-doc (str "https://www.metabase.com/docs/latest/forms.html"
                                                               "#south-america-s%C3%A3o-paulo---sa-east-1")))
                             "18.228.120.123")))))))

(deftest ^:parallel table-padding-test
  (testing "the alignment padding of a table row goes, and the cells keep their text"
    (with-docs {"table.md" (str/join "\n" ["# Table"
                                           ""
                                           "## Props"
                                           ""
                                           "| Property                 | Type      |"
                                           "| :----------------------- | :-------: |"
                                           "| `withTitle`              | `boolean` |"
                                           ""
                                           "Text  with  two  spaces."])}
      (fn []
        (is (= (str/join "\n" ["## Props"
                               ""
                               "| Property | Type |"
                               "| :--- | :---: |"
                               "| `withTitle` | `boolean` |"
                               ""
                               "Text  with  two  spaces."])
               (:text (doctor.docs/read-doc "table.md#props"))))))))

(deftest ^:parallel same-page-links-test
  (with-docs {"questions/start.md" (str/join "\n" ["# Start"
                                                   ""
                                                   "See [filters](#filters) and [joins][joins]."
                                                   ""
                                                   "## Filters"
                                                   ""
                                                   "Filter text."
                                                   ""
                                                   "[joins]: #filters"])
              "README.md"          "# Docs\n\n## Filters\n\nThe filters of README.md."}
    (fn []
      (testing "a link to a section of the same page becomes path#anchor, which read_doc reads"
        (is (str/includes? (:text (doctor.docs/read-doc "questions/start.md"))
                           "See [filters](questions/start.md#filters) and [joins][joins]."))
        (is (str/includes? (:text (doctor.docs/read-doc "questions/start.md"))
                           "[joins]: questions/start.md#filters"))
        (is (str/starts-with? (:text (doctor.docs/read-doc "questions/start.md#filters")) "## Filters\n\nFilter text.")))
      (testing "an anchor with no page names no page, also not README.md"
        (is (nil? (doctor.docs/read-doc "#filters"))))
      (testing "a docs root path with an anchor is README.md"
        (is (= "README.md" (:path (doctor.docs/read-doc "/docs/latest/#filters"))))))))

(deftest ^:parallel section-reference-definitions-test
  (testing "a section ends with the definitions of the reference links that it uses, also from the end of the page"
    (with-docs {"guide.md" (str/join "\n" ["# Guide"
                                           ""
                                           "## Problems"
                                           ""
                                           "- [Cannot view a dashboard][viewing] and [Groups][]."
                                           "- [Inline](other.md) and [not a reference]."
                                           ""
                                           "[local]: local.md"
                                           "See [local]."
                                           ""
                                           "## Other"
                                           ""
                                           "Text."
                                           ""
                                           "[viewing]: ./viewing.md"
                                           "[groups]: groups.md#mapping"
                                           "[unused]: unused.md"])}
      (fn []
        (is (= (str/join "\n" ["## Problems"
                               ""
                               "- [Cannot view a dashboard][viewing] and [Groups][]."
                               "- [Inline](other.md) and [not a reference]."
                               ""
                               "[local]: local.md"
                               "See [local]."
                               ""
                               ""
                               "[viewing]: viewing.md"
                               "[groups]: groups.md#mapping"])
               (:text (doctor.docs/read-doc "guide.md#problems"))))))))

(deftest ^:parallel sdk-type-pages-test
  (testing "the snippet of an SDK type is a page at the path that the SDK snippets link to"
    (with-docs {"embedding/sdk/api/snippets/MetabaseQuestion.md"
                (str "Intro.\n\n## Properties\n\n| <a id=\"entityid\"></a> `entityId` | `string` |\n\n"
                     "## Methods\n\nNone.")
                "embedding/sdk/questions.md"
                "# Questions\n\n## Props\n\nA [question](/docs/latest/embedding/sdk/api/MetabaseQuestion.md) entityId."}
      (fn []
        (let [{:keys [title url text]} (doctor.docs/read-doc "/docs/latest/embedding/sdk/api/MetabaseQuestion.md")]
          (is (= "MetabaseQuestion" title))
          (is (str/ends-with? url "/embedding/sdk/api/MetabaseQuestion.html"))
          (is (str/includes? text "`entityId` | `string` |")))
        (testing "an HTML anchor of a table row reads the section that holds the row"
          (let [{:keys [text url]} (doctor.docs/read-doc "embedding/sdk/api/MetabaseQuestion.md#entityid")]
            (is (str/starts-with? text "## Properties\n"))
            (is (not (str/includes? text "None.")))
            (is (str/ends-with? url "/MetabaseQuestion.html#entityid"))))
        (is (nil? (doctor.docs/read-doc "embedding/sdk/api/snippets/MetabaseQuestion.md")))))))

(deftest ^:parallel sdk-type-pages-search-test
  (with-docs {"embedding/sdk/api/snippets/ThingProps.md"
              (str "The introword.\n\n## Properties\n\n<!-- [<snippet properties>] -->\n\nThe tableword.\n\n"
                   "<!-- [<endsnippet properties>] -->\n\n## Thing()\n\n<!-- [<snippet thing()>] -->\n\n"
                   "`Thing: (props: ThingProps)`\n\n<!-- [<endsnippet thing()>] -->")
              "embedding/sdk/api/snippets/index.md" "## ThingProps\n\nThe indexword."
              "embedding/things.md"
              (str "# Things\n\n"
                   "{% include_file \"{{ dirname }}/sdk/api/snippets/ThingProps.md\" snippet=\"properties\" %}")}
    (fn []
      (testing "the search finds the text of an SDK type that the page that includes the type does not show"
        (is (= ["embedding/sdk/api/ThingProps.md"] (map :path (doctor.docs/search "introword")))))
      (testing "the search finds the included part on both pages"
        (is (= #{"embedding/sdk/api/ThingProps.md" "embedding/things.md"}
               (set (map :path (doctor.docs/search "tableword"))))))
      (testing "the snippet markers of a type page are not in its text, and not the matching line of a hit"
        (is (= "`Thing: (props: ThingProps)`"
               (:snippet (m/find-first #(= "thing" (:anchor %)) (doctor.docs/search "Thing")))))
        (is (not (str/includes? (:text (doctor.docs/read-doc "embedding/sdk/api/ThingProps.md")) "<!--"))))
      (testing "the search skips the list of all the SDK types, which read_doc reads"
        (is (= [] (doctor.docs/search "indexword")))
        (is (some? (doctor.docs/read-doc "embedding/sdk/api/index.md")))))))

(deftest ^:parallel read-md-tree-test
  (testing "the doc files of a folder: the Markdown files, without the parts that are not docs, with `\\n` line ends"
    (let [root (Files/createTempDirectory "doctor docs tree" (make-array FileAttribute 0))]
      (try
        (doseq [[path text] {"a.md"                                   "# A"
                             "sub/b.md"                               "# B\r\nText."
                             "notes.txt"                              "Not Markdown."
                             "CONTRIBUTING.md"                        "# Contributing"
                             "developers-guide/start.md"              "# Developers"
                             "util/c.md"                              "# Util"
                             "embedding/node_modules/react/README.md" "# React"}]
          (io/make-parents (io/file (str root) path))
          (spit (io/file (str root) path) text))
        ;; Bytes that are not UTF-8.
        (Files/write (.resolve root "bad.md") (byte-array [(unchecked-byte 0xC3) (unchecked-byte 0x28)])
                     ^"[Ljava.nio.file.OpenOption;" (make-array OpenOption 0))
        (is (= {"a.md" "# A", "sub/b.md" "# B\nText."}
               (#'doctor.docs/read-md-tree root)))
        (finally
          (doseq [^File f (reverse (file-seq (.toFile root)))]
            (.delete f)))))))

(deftest ^:parallel read-docs-from-jar-test
  (testing "in a jar, the docs come from its `bundled-docs` folder, also when the working directory has a `docs/` folder"
    (is (.isDirectory (io/file "docs")))
    (mt/with-temp-file [jar "doctor bundled docs test.jar"]
      (with-open [zip (ZipOutputStream. (FileOutputStream. jar))]
        ;; A class loader finds a folder of a jar only when the jar has an entry for the folder, as the uberjar has.
        (.putNextEntry zip (ZipEntry. "bundled-docs/"))
        (.closeEntry zip)
        (doseq [[path text] {;; `u.files/running-from-jar?` looks for this resource.
                             "metabase/.keep-me"      ""
                             "bundled-docs/a.md"      "# A"
                             "bundled-docs/sub/b.md"  "# B"
                             "bundled-docs/util/c.md" "# C"
                             "other/d.md"             "# D"}]
          (.putNextEntry zip (ZipEntry. ^String path))
          (.write zip (.getBytes ^String text "UTF-8"))
          (.closeEntry zip)))
      (let [before (.getContextClassLoader (Thread/currentThread))]
        (try
          ;; No parent, so that the class loader finds the `metabase/.keep-me` of the jar, not the one of `resources/`.
          (.setContextClassLoader (Thread/currentThread)
                                  (URLClassLoader. (into-array URL [(.toURL (.toURI (File. ^String jar)))]) nil))
          (is (= {"a.md" "# A", "sub/b.md" "# B"}
                 (#'doctor.docs/read-files)))
          (finally
            (.setContextClassLoader (Thread/currentThread) before)))))))
