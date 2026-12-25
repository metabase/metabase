(ns metabase.channel.render.markdown-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.channel.render.markdown :as markdown]
   [metabase.util :as u]))

(defn- slack
  ([markdown]
   (slack markdown nil))
  ([markdown site-url]
   (markdown/process-markdown markdown :slack site-url)))

(defn- escape
  [text]
  (@#'markdown/escape-text text))

(deftest ^:parallel process-markdown-slack-test
  (testing "Headers are converted to bold text"
    (is (= "*header*"          (slack "# header")))
    (is (= "*header*"          (slack "## header")))
    (is (= "*header*"          (slack "### header")))
    (is (= "*header*"          (slack "#### header")))
    (is (= "*header*"          (slack "##### header")))
    (is (= "*header*"          (slack "###### header")))
    (is (= "*header*"          (slack "header\n=========")))
    (is (= "*header*"          (slack "header\n---------")))
    (is (= "*header*\ncontent" (slack "# header\ncontent")))))

(deftest ^:parallel process-markdown-slack-test-2
  (testing "Bold and italic text uses Slack's syntax"
    (is (= "*bold*"   (slack "**bold**")))
    (is (= "*bold*"   (slack "__bold__")))
    (is (= "_italic_" (slack "*italic*")))
    (is (= "_italic_" (slack "_italic_")))
    (is (= "_*both*_" (slack "***both***")))
    (is (= "*_both_*" (slack "__*both*__")))
    (is (= "*_both_*" (slack "**_both_**")))
    (is (= "_*both*_" (slack "___both___")))))

(deftest ^:parallel process-markdown-slack-test-3
  (testing "Nested bold or italic only render the top-level syntax"
    (is (= "*bold extra bold*"           (slack "**bold **extra bold****")))
    (is (= "*bold extra extra bold*"     (slack "**bold **extra **extra bold******")))
    (is (= "*bold extra bold*"           (slack "__bold __extra bold____")))
    (is (= "*bold extra extra bold*"     (slack "__bold __extra __extra bold______")))
    (is (= "_italic extra italic_"       (slack "*italic *extra italic**")))
    (is (= "_italic extra extra italic_" (slack "*italic *extra *extra italic***")))
    (is (= "_italic extra italic_"       (slack "_italic _extra italic__")))
    (is (= "_italic extra extra italic_" (slack "_italic _extra _extra italic___")))))

(deftest ^:parallel process-markdown-slack-test-4
  (testing "Lines are correctly split or joined"
    (is (= "foo bar"  (slack "foo\nbar")))
    (is (= "foo\nbar" (slack "foo\n\nbar")))
    (is (= "foo\nbar" (slack "foo  \nbar")))
    (is (= "foo\nbar" (slack "foo\\\nbar")))))

(deftest ^:parallel process-markdown-slack-test-5
  (testing "Horizontal lines are created using box drawing characters"
    (is (= "───────────────────"               (slack "----")))
    (is (= "text\n\n───────────────────\ntext" (slack "text\n\n----\ntext")))))

(deftest ^:parallel process-markdown-slack-test-6
  (testing "Code blocks are preserved"
    (is (= "`code`"                (slack "`code`")))
    (is (= "```\ncode\nblock```"   (slack "    code\n    block")))
    (is (= "```\ncode\nblock\n```" (slack "```\ncode\nblock\n```")))
    (is (= "```\ncode\nblock\n```" (slack "```lang\ncode\nblock\n```")))
    (is (= "```\ncode\nblock\n```" (slack "~~~\ncode\nblock\n~~~")))))

(deftest ^:parallel process-markdown-slack-test-7
  (testing "Blockquotes are preserved"
    (is (= ">block"               (slack ">block")))
    (is (= ">block"               (slack "> block")))
    (is (= ">block quote"         (slack ">block\n>quote")))
    (is (= ">block quote"         (slack ">block\n>quote")))
    (is (= ">• quoted\n>• list"   (slack "> * quoted\n> * list")))
    (is (= ">1. quoted\n>2. list" (slack "> 1. quoted\n> 1. list")))
    (is (= ">quote\n>• footer"    (slack ">quote\n>- footer")))))

(deftest ^:parallel process-markdown-slack-test-8
  (testing "Links use Slack's syntax, tooltips are dropped, link formatting is preserved"
    (is (= "<https://metabase.com|Metabase>"   (slack "[Metabase](https://metabase.com)")))
    (is (= "<https://metabase.com|Metabase>"   (slack "[Metabase](https://metabase.com \"tooltip\")")))
    (is (= "<https://metabase.com|_Metabase_>" (slack "[*Metabase*](https://metabase.com)")))
    (is (= "<https://metabase.com|_Metabase_>" (slack "[_Metabase_](https://metabase.com)")))
    (is (= "<https://metabase.com|*Metabase*>" (slack "[**Metabase**](https://metabase.com)")))
    (is (= "<https://metabase.com|*Metabase*>" (slack "[__Metabase__](https://metabase.com)")))
    (is (= "<https://metabase.com|`Metabase`>" (slack "[`Metabase`](https://metabase.com)")))))

(deftest ^:parallel process-markdown-slack-test-9
  (testing "Relative links are resolved to the provided site URL"
    (is (= "<https://example.com/foo|Metabase>" (slack "[Metabase](/foo)" "https://example.com")))))

(deftest ^:parallel process-markdown-slack-test-10
  (testing "Auto-links are preserved"
    (is (= "<http://metabase.com>"                        (slack "<http://metabase.com>")))
    (is (= "<mailto:test@metabase.com>"                   (slack "<mailto:test@metabase.com>")))
    (is (= "<mailto:test@metabase.com|test@metabase.com>" (slack "<test@metabase.com>")))))

(deftest ^:parallel process-markdown-slack-test-11
  (testing "Bare URLs and email addresses are parsed as links"
    (is (= "<https://metabase.com>"                       (slack "https://metabase.com")))
    (is (= "<mailto:test@metabase.com|test@metabase.com>" (slack "test@metabase.com")))))

(deftest ^:parallel process-markdown-slack-test-12
  (testing "Link references render as normal links"
    (is (= "<https://metabase.com|metabase>" (slack "[metabase]: https://metabase.com\n[metabase]")))
    (is (= "<https://metabase.com|Metabase>" (slack "[Metabase]: https://metabase.com\n[Metabase]")))
    (is (= "<https://metabase.com|Metabase>" (slack "[METABASE]: https://metabase.com\n[Metabase]")))
    (is (= "<https://metabase.com|Metabase>" (slack "[Metabase]: https://metabase.com \"tooltip\"\n[Metabase]")))))

(deftest ^:parallel process-markdown-slack-test-13
  (testing "Lists are rendered correctly using raw text"
    (is (= "• foo\n• bar"   (slack "* foo\n* bar")))
    (is (= "• foo\n• bar"   (slack "- foo\n- bar")))
    (is (= "• foo\n• bar"   (slack "+ foo\n+ bar")))
    (is (= "1. foo\n2. bar" (slack "1. foo\n2. bar")))
    (is (= "1. foo\n2. bar" (slack "1. foo\n1. bar")))))

(deftest ^:parallel process-markdown-slack-test-14
  (testing "Nested lists are rendered correctly"
    (is (= "1. foo\n    1. bar"                     (slack "1. foo\n   1. bar")))
    (is (= "• foo\n    • bar"                       (slack "* foo\n   * bar")))
    (is (= "1. foo\n    • bar"                      (slack "1. foo\n   * bar")))
    (is (= "• foo\n    1. bar"                      (slack "* foo\n   1. bar")))
    (is (= "• foo\n    1. bar\n    2. baz"          (slack "* foo\n   1. bar\n   2. baz")))
    (is (= "• foo\n    1. bar\n• baz"               (slack "* foo\n   1. bar\n* baz")))
    (is (= "• foo\n    >quote"                      (slack "* foo\n   >quote")))
    (is (= "• foo\n    ```\n    codeblock\n    ```" (slack "* foo\n    ```\n    codeblock\n    ```")))))

(deftest ^:parallel process-markdown-slack-test-15
  (testing "Characters that are escaped in Markdown are preserved as plain text"
    (is (= "\\" (slack "\\\\")))
    (is (= "/"  (slack "\\/")))
    (is (= "'"  (slack "\\'")))
    (is (= "["  (slack "\\[")))
    (is (= "]"  (slack "\\]")))
    (is (= "("  (slack "\\(")))
    (is (= ")"  (slack "\\)")))
    (is (= "{"  (slack "\\{")))
    (is (= "}"  (slack "\\}")))
    (is (= "#"  (slack "\\#")))
    (is (= "+"  (slack "\\+")))
    (is (= "-"  (slack "\\-")))
    (is (= "."  (slack "\\.")))
    (is (= "!"  (slack "\\!")))
    (is (= "$"  (slack "\\$")))
    (is (= "%"  (slack "\\%")))
    (is (= "^"  (slack "\\^")))
    (is (= "="  (slack "\\=")))
    (is (= "|"  (slack "\\|")))
    (is (= "?"  (slack "\\?")))))

(deftest ^:parallel process-markdown-slack-test-16
  (testing "Certain characters that are escaped in Markdown are surrounded by zero-width characters for Slack"
    (is (= "\u00ad&\u00ad" (slack "\\&")))
    (is (= "\u00ad>\u00ad" (slack "\\>")))
    (is (= "\u00ad<\u00ad" (slack "\\<")))
    (is (= "\u00ad*\u00ad" (slack "\\*")))
    (is (= "\u00ad_\u00ad" (slack "\\_")))
    (is (= "\u00ad`\u00ad" (slack "\\`")))))

(deftest ^:parallel process-markdown-slack-test-17
  (testing "Images in Markdown are converted to links, with alt text preserved"
    (is (= "<image.png|[Image]>"           (slack "![](image.png)")))
    (is (= "<image.png|[Image: alt-text]>" (slack "![alt-text](image.png)")))))

(deftest ^:parallel process-markdown-slack-test-18
  (testing "Image references are treated the same as normal images"
    (is (=  "<image.png|[Image]>"           (slack "![][ref]\n\n[ref]: image.png")))
    (is (=  "<image.png|[Image: alt-text]>" (slack "![alt-text][ref]\n\n[ref]: image.png")))
    (is (=  "<image.png|[Image]>"           (slack "![][Ref]\n\n[REF]: image.png")))))

(deftest ^:parallel process-markdown-slack-test-19
  (testing "Linked images include link target in parentheses"
    (is (= "<image.png|[Image]>\n(https://metabase.com)"  (slack "[![](image.png)](https://metabase.com)")))
    (is (=  "<image.png|[Image]>\n(https://metabase.com)" (slack "[![][ref]](https://metabase.com)\n\n[ref]: image.png")))))

(deftest ^:parallel process-markdown-slack-test-20
  (testing "Raw HTML in Markdown is passed through unmodified, aside from angle brackets being
           escaped with zero-width characters"
    (is (= (escape "<h1>header</h1>")              (slack "<h1>header</h1>")))
    (is (= (escape "<em>bold</em>")                (slack "<em>bold</em>")))
    (is (= (escape "<body><h1>header</h1></body>") (slack "<body><h1>header</h1></body>")))
    (is (= (escape "<p>&gt;</p>")                  (slack "<p>&gt;</p>")))
    (is (= (escape "<img src=\"img.png\" />")      (slack "<img src=\"img.png\" />")))
    (is (= (escape "<script>alert(1)</script>")    (slack "<script>alert(1)</script>")))
    (is (= (escape "<h1><!-- comment --></h1>")    (slack "<h1><!-- comment --></h1>")))
    (is (= (escape "<em><!-- comment --></em>")    (slack "<em><!-- comment --></em>")))
    (is (= (escape "<!-- <p>comm\nent</p> -->")    (slack "<!-- <p>comm\nent</p> -->")))
    (is (= (escape "<!-- <p>comm\nent</p> -->")    (slack "<!-- <p>comm\nent</p> -->")))
    (is (= (escape "<!DOCTYPE html>")              (slack "<!DOCTYPE html>")))))

(deftest ^:parallel process-markdown-slack-test-21
  (testing "HTML entities (outside of HTML tags) are converted to Unicode"
    (is (= "&" (slack "&amp;")))
    (is (= ">" (slack "&gt;")))
    (is (= "ℋ" (slack "&HilbertSpace;")))))

(deftest ^:parallel process-markdown-slack-test-22
  (testing "Square brackets that aren't used for a link are left as-is (#20993)"
    (is (= "[]"     (slack "[]")))
    (is (= "[test]" (slack "[test]")))))

(defn- html
  ([markdown]
   (html markdown nil))
  ([markdown site-url]
   (markdown/process-markdown markdown :html site-url)))

(deftest ^:parallel process-markdown-email-test
  (testing "HTML is generated correctly from Markdown input for emails. Not an exhaustive test suite since parsing and
           rendering is fully handled by flexmark."
    (is (= "<h1>header</h1>\n"
           (html "# header")))
    (is (= "<p><strong>bold</strong></p>\n"
           (html "**bold**")))
    (is (= "<p><a href=\"https://metabase.com\" title=\"tooltip\">Metabase</a></p>\n"
           (html "[Metabase](https://metabase.com \"tooltip\")")))
    (is (= "<ol>\n<li>foo\n<ol>\n<li>bar</li>\n</ol>\n</li>\n</ol>\n"
           (html "1. foo\n   1. bar")))
    (is (= "<p>/</p>\n"
           (html "\\/")))
    (doseq [site-url ["https://example.com" "https://example.com/"]]
      (is (= "<p><img src=\"https://example.com/image.png\" alt=\"alt-text\" /></p>\n"
             (html "![alt-text](/image.png)" site-url)))
      (is (= "<p><img src=\"https://example.com/image.png\" alt=\"alt-text\" /></p>\n"
             (html "![alt-text](image.png)" site-url)))
      (is (= "<p><a href=\"https://example.com/dashboard/1\">dashboard 1</a></p>\n"
             (html "[dashboard 1](/dashboard/1)" site-url))))
    (testing "a site URL with a path keeps it"
      (doseq [site-url ["https://example.com/metabase" "https://example.com/metabase/"]]
        (is (= "<p><a href=\"https://example.com/metabase/dashboard/1\">dashboard 1</a></p>\n"
               (html "[dashboard 1](/dashboard/1)" site-url)))
        (is (= "<p><a href=\"https://example.com/metabase/dashboard/1\">dashboard 1</a></p>\n"
               (html "[dashboard 1](dashboard/1)" site-url)))
        (is (= "<p><img src=\"https://example.com/metabase/image.png\" alt=\"alt-text\" /></p>\n"
               (html "![alt-text](/image.png)" site-url)))))))

(defn- link-target
  "The href or src that `markdown` renders with `site-url`."
  [markdown site-url]
  (second (re-find #"(?:href|src)=\"([^\"]*)\"" (html markdown site-url))))

(deftest ^:parallel process-markdown-site-path-test
  (testing "a path-absolute link gets the site URL's path unless it is already under it"
    (doseq [[uri at-root under-path]
            [["/1:2"                  "https://example.com/1:2"                  "https://example.com/metabase/1:2"]
             ["/10:30-report"         "https://example.com/10:30-report"         "https://example.com/metabase/10:30-report"]
             ["/reports:daily"        "https://example.com/reports:daily"        "https://example.com/metabase/reports:daily"]
             ["/javascript:alert(1)"  "https://example.com/javascript:alert(1)"  "https://example.com/metabase/javascript:alert(1)"]
             ["/data:text/html,hi"    "https://example.com/data:text/html,hi"    "https://example.com/metabase/data:text/html,hi"]
             ["/dashboard/1"          "https://example.com/dashboard/1"          "https://example.com/metabase/dashboard/1"]
             ["/metabase/dashboard/1" "https://example.com/metabase/dashboard/1" "https://example.com/metabase/dashboard/1"]
             ["/metabase"             "https://example.com/metabase"             "https://example.com/metabase"]
             ["/metabase?x=1"         "https://example.com/metabase?x=1"         "https://example.com/metabase?x=1"]
             ["/metabase#a"           "https://example.com/metabase#a"           "https://example.com/metabase#a"]
             ["/metabasefoo/x"        "https://example.com/metabasefoo/x"        "https://example.com/metabase/metabasefoo/x"]
             ["//evil.com/a"          "https://evil.com/a"                       "https://evil.com/a"]
             ["dashboard/1"           "https://example.com/dashboard/1"          "https://example.com/metabase/dashboard/1"]
             ["https://other.com/a"   "https://other.com/a"                      "https://other.com/a"]]
            [site-url expected] [["https://example.com" at-root]
                                 ["https://example.com/" at-root]
                                 ["https://example.com/metabase" under-path]
                                 ["https://example.com/metabase/" under-path]]]
      (testing (str uri " with " site-url)
        (is (= expected (link-target (str "[x](" uri ")") site-url)))
        (is (= expected (link-target (str "![x](" uri ")") site-url)))
        (is (= (str "<" expected "|x>") (slack (str "[x](" uri ")") site-url)))))))

(deftest ^:parallel process-markdown-email-test-2
  (testing "Bare URLs and email addresses are converted to links"
    (is (= "<p><a href=\"https://metabase.com\">https://metabase.com</a></p>\n"
           (html "https://metabase.com")))
    (is (= "<p><a href=\"mailto:test@metabase.com\">test@metabase.com</a></p>\n"
           (html "test@metabase.com")))))

(deftest ^:parallel process-markdown-email-test-3
  (testing "Link references render as normal links"
    (is (= "<p><a href=\"https://metabase.com\">metabase</a></p>\n"
           (html "[metabase]: https://metabase.com\n[metabase]")))))

(deftest ^:parallel process-markdown-email-test-4
  (testing "Lone square brackets are preserved as-is (#20993)"
    (is (= "<p>[]</p>\n"     (html "[]")))
    (is (= "<p>[test]</p>\n" (html "[test]")))))

(deftest ^:parallel process-markdown-email-test-5
  (testing "HTML in the source markdown is escaped properly, but HTML entities are retained"
    (is (= "<p>&lt;h1&gt;header&lt;/h1&gt;</p>\n" (html "<h1>header</h1>")))
    (is (= "<p>&amp;</p>\n"                       (html "&amp;")))))

(deftest ^:parallel process-markdown-link-scheme-test
  (testing "Only links/images with allow-listed URI schemes are rendered"
    (doseq [markdown ["[x](javascript:alert(1))"
                      "[x](JaVaScRiPt:alert(1))"
                      "[x](JAVASCRIPT:alert(1))"
                      "[x](javascript&#58;alert(1))"
                      "[x](vbscript:msgbox(1))"
                      "[x](data:text/html;base64,PHNjcmlwdD5hbGVydCgxKTwvc2NyaXB0Pg==)"
                      "![x](data:text/html;base64,PHNjcmlwdD4=)"]
            :let     [rendered (u/lower-case-en (html markdown))]
            scheme   ["javascript" "vbscript" "data:"]]
      (testing (str markdown " does not render " scheme)
        (is (not (str/includes? rendered scheme)))))))

(deftest ^:parallel process-markdown-link-scheme-slack-test
  (testing "Links with non-allow-listed schemes render as their text alone in Slack"
    (is (= "x" (slack "[x](javascript:alert(1))")))
    (is (= "x" (slack "[x](DaTa:text/html;base64,PHNjcmlwdD4=)")))
    (is (= "x" (slack "[x][ref]\n\n[ref]: javascript:alert(1)")))
    (is (= "[x]" (slack "[x]")) "a bare bracket pair with no reference is still restored"))
  (testing "Images with non-allow-listed schemes render as their placeholder alone in Slack"
    (is (= "[Image: x]" (slack "![x](javascript:alert(1))")))
    (is (= "[Image]"    (slack "![](data:text/html;base64,PHNjcmlwdD4=)")))
    (is (= "[Image: x]" (slack "![x][ref]\n\n[ref]: javascript:alert(1)"))))
  (testing "Slack image sources are resolved against the site URL and allow inline base64 images"
    (is (= "<https://example.com/a.png|[Image: x]>" (slack "![x](/a.png)" "https://example.com")))
    (is (= "<https://example.com/a.png|[Image: x]>" (slack "![x][ref]\n\n[ref]: a.png" "https://example.com")))
    (is (= "<data:image/png;base64,iVBORw0KGgo=|[Image: x]>" (slack "![x](data:image/png;base64,iVBORw0KGgo=)")))))

(deftest ^:parallel process-markdown-allowed-scheme-case-test
  (testing "Scheme allow-listing is case-insensitive for allowed schemes too"
    (is (= "<p><a href=\"HTTPS://metabase.com\">x</a></p>\n" (html "[x](HTTPS://metabase.com)")))))

(deftest ^:parallel process-markdown-data-image-test
  (testing "Inline base64 images render like they do in the app's markdown renderer"
    (is (= "<p><img src=\"data:image/png;base64,iVBORw0KGgo=\" alt=\"x\" /></p>\n"
           (html "![x](data:image/png;base64,iVBORw0KGgo=)" "https://example.com")))
    (is (= "<p><img src=\"data:image/svg+xml;base64,PHN2Zy8+\" alt=\"x\" /></p>\n"
           (html "![x](data:image/svg+xml;base64,PHN2Zy8+)" "https://example.com")))))

(deftest ^:parallel process-markdown-malformed-uri-test
  (testing "A link destination that isn't a parseable URI drops the link instead of aborting the render"
    (doseq [markdown ["[x](data:text/html,<b>y</b>)"
                      "[x](<http://exa mple.com/foo>)"]
            channel  [:html :slack]
            :let     [rendered (markdown/process-markdown markdown channel "https://example.com")]]
      (testing (format "%s via %s" markdown channel)
        (is (string? rendered))
        (is (not (str/includes? (u/lower-case-en rendered) "data:text")))))))
