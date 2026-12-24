(ns metabase.metabot.agent.described-sections-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.agent.described-sections :as described-sections]
   [metabase.metabot.agent.user-context :as user-context]
   [metabase.metabot.tmpl :as te]
   [metabase.test :as mt]))

(defn- table
  "A synthetic `<table>` section of table `id` named `table-name`, with `body` lines."
  [id table-name & body]
  (str/join "\n" (concat [(format "<table id=\"%s\", name=\"%s\" database_id=\"1\">" id table-name)]
                         body
                         ["</table>"])))

(defn- viewing
  "A viewing text that holds `sections`, the way the viewing context renders items."
  [& sections]
  (str/join "\n\n" (map #(str "The user is currently looking at the rows of a table:\n" %) sections)))

(def ^:private shorten described-sections/shorten-described-sections)

(deftest ^:parallel no-replayed-texts-keeps-the-text-test
  (testing "with no history, the text stays as it is, also its trailing newlines"
    (doseq [text ["" "\n" "No sections here.\n\n" (viewing (table 5 "ORDERS" "v1")) (str (viewing (table 5 "ORDERS" "v1")) "\n\n")]]
      (is (= text (shorten text []))))))

(deftest ^:parallel replaces-a-section-equal-to-the-latest-replayed-one-test
  (let [orders (table 5 "ORDERS" "v1")]
    (is (= (str "The user is currently looking at the rows of a table:\n"
                "Table \"ORDERS\" (ID 5): the same description as the latest one earlier in this conversation.")
           (shorten (viewing orders) [(str "<context>\n" orders "\n</context>\nHi")])))))

(deftest ^:parallel keeps-a-section-when-the-latest-replayed-one-differs-test
  (testing "v1, then v2, then v1: the latest earlier description is v2, so v1 goes out in full"
    (let [v1 (table 5 "ORDERS" "v1")
          v2 (table 5 "ORDERS" "v2")]
      (is (= (viewing v1) (shorten (viewing v1) [v1 v2])))
      (testing "and v1 after v1 after v2 points to the latest one"
        (is (str/includes? (shorten (viewing v1) [v2 v1]) "the same description as the latest one"))))))

(deftest ^:parallel points-to-an-earlier-item-of-the-same-block-test
  (let [orders (table 5 "ORDERS" "v1")]
    (testing "two items describe the same table: the second one points to the first"
      (is (= (str "The user is currently looking at the rows of a table:\n" orders "\n\n"
                  "The user is currently looking at the rows of a table:\n"
                  "Table \"ORDERS\" (ID 5): described above in this message.")
             (shorten (viewing orders orders) []))))
    (testing "a different text of the same table in one block goes out in full"
      (is (= (viewing orders (table 5 "ORDERS" "v2"))
             (shorten (viewing orders (table 5 "ORDERS" "v2")) []))))))

(deftest ^:parallel latest-text-in-the-block-comes-before-the-replayed-one-test
  (let [v1 (table 5 "ORDERS" "v1")
        v2 (table 5 "ORDERS" "v2")]
    (testing "the block prints v1, then v2: v2 goes out in full, also when the latest replayed copy is v2"
      (is (= (viewing v1 v2) (shorten (viewing v1 v2) [v2]))))
    (testing "the block prints v1, v2, v1: the second v1 goes out in full, because the latest text above it is v2"
      (let [same (str "Table \"ORDERS\" (ID 5): the same description as the latest one earlier in this conversation.")]
        (is (= (str/replace-first (viewing v1 v2 v1) v1 same)
               (shorten (viewing v1 v2 v1) [v1]))))
      (is (= (viewing v1 v2 v1) (shorten (viewing v1 v2 v1) []))))))

(deftest ^:parallel matches-a-model-by-its-mismatched-tags-test
  (let [model (str/join "\n" ["<metabase-model id=\"7\" name=\"Orders model\" is_verified=\"false\" database_id=\"1\">"
                              "### Description"
                              "</model>"])]
    (is (= "Model \"Orders model\" (ID 7): the same description as the latest one earlier in this conversation."
           (shorten model [model])))))

(deftest ^:parallel matches-questions-and-metrics-test
  (let [question (str/join "\n" ["<metabase_question id=\"9\" is_verified=\"false\">"
                                 "<name>Orders by month</name>"
                                 "</metabase_question>"])
        metric   (str/join "\n" ["<metric id=\"3\", name=\"Revenue\" is_verified=\"true\">"
                                 "### Metric Description"
                                 "</metric>"])]
    (is (= "Question \"Orders by month\" (ID 9): the same description as the latest one earlier in this conversation."
           (shorten question [question])))
    (is (= "Metric \"Revenue\" (ID 3): the same description as the latest one earlier in this conversation."
           (shorten metric [metric])))))

(deftest ^:parallel a-short-line-is-not-a-description-test
  (testing "turn 2 sent a short line, so in turn 3 the latest full description is still turn 1's"
    (let [text  (viewing (table 5 "ORDERS" "v1"))
          turn2 (shorten text [text])]
      (is (not= text turn2))
      (is (= turn2 (shorten text [text turn2]))))))

(def ^:private columns-header user-context/columns-header)

(defn- adhoc
  "A synthetic ad-hoc item's text with the column `lines`, followed by `after`."
  [lines after]
  (str/join "\n" (concat ["The user is currently in the notebook editor viewing a query." columns-header]
                         lines
                         after)))

(deftest ^:parallel column-list-follows-the-latest-rule-test
  (let [v1    (adhoc ["- \"ID\"" "- \"TOTAL\""] ["" "Tables used:"])
        v2    (adhoc ["- \"ID\""] ["" "Tables used:"])
        short (str "The user is currently in the notebook editor viewing a query.\n"
                   "Columns the query can use: the same list as the latest one earlier in this conversation.\n"
                   "\nTables used:")]
    (testing "the same list as the latest earlier one becomes one line"
      (is (= short (shorten v1 [v1]))))
    (testing "a different latest list keeps the list"
      (is (= v1 (shorten v1 [v1 v2]))))
    (testing "the short line is not a list, so a third turn still finds the first turn's list"
      (is (= short (shorten v1 [v1 short]))))
    (testing "two items of one block with the same list: the second one points to the first"
      (is (= (str v1 "\n\n"
                  "The user is currently in the notebook editor viewing a query.\n"
                  "Columns the query can use: the same list as above in this message.\n"
                  "\nTables used:")
             (shorten (str v1 "\n\n" v1) []))))
    (testing "a list at the end of the text, with no blank line after it"
      (let [at-end (adhoc ["- \"ID\""] [])]
        (is (= (str "The user is currently in the notebook editor viewing a query.\n"
                    "Columns the query can use: the same list as the latest one earlier in this conversation.")
               (shorten at-end [(str at-end "\n\nTables used:")])))))))

(deftest column-header-matches-the-rendered-one-test
  (testing "the matcher finds the column list of a real ad-hoc render"
    (mt/with-current-user (mt/user->id :crowberto)
      (let [mp    (mt/metadata-provider)
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                      (lib/aggregate (lib/count)))
            text  (user-context/format-viewing-context {:user_is_viewing [{:type "adhoc" :id "q" :query query}]})]
        (is (str/includes? text columns-header))
        (is (str/includes? (shorten text [text])
                           "Columns the query can use: the same list as the latest one earlier in this conversation."))))))

(deftest ^:parallel section-in-a-tool-result-counts-test
  (let [orders (table 5 "ORDERS" "v1")]
    (is (str/includes? (shorten (viewing orders)
                                [(str "<resources>\n<resource uri=\"metabase://table/5/fields\">\n" orders
                                      "\n</resource>\n</resources>")])
                       "the same description as the latest one earlier"))))

(defn- rendered-table
  "The `<table>` section of the table `table-id`, as the viewing context renders it for the current user."
  [table-id]
  (re-find #"(?s)(?m)^<table id=.*?\n</table>$"
           (user-context/format-viewing-context {:user_is_viewing [{:type "table" :id table-id}]})))

(deftest related-tables-stay-inside-their-table-test
  (mt/with-current-user (mt/user->id :crowberto)
    (let [orders   (rendered-table (mt/id :orders))
          products (rendered-table (mt/id :products))]
      (testing "ORDERS renders PRODUCTS and PEOPLE as related tables inside its own section"
        (is (str/includes? orders "<related-table"))
        (is (str/includes? orders "name=\"PRODUCTS\""))
        (is (str/includes? orders "name=\"PEOPLE\"")))
      (testing "the whole ORDERS section, with its related tables, is one section"
        (is (= (format "Table \"ORDERS\" (ID %d): the same description as the latest one earlier in this conversation."
                       (mt/id :orders))
               (shorten orders [orders]))))
      (testing "a history that describes PRODUCTS shortens nothing inside ORDERS"
        (is (= orders (shorten orders [products])))))))

(deftest small-table-is-shortened-test
  (testing "there is no size floor: a small table such as VENUES is shortened too"
    (mt/with-current-user (mt/user->id :crowberto)
      (let [venues (rendered-table (mt/id :venues))]
        (is (= (format "Table \"VENUES\" (ID %d): the same description as the latest one earlier in this conversation."
                       (mt/id :venues))
               (shorten venues [venues])))))))

(deftest ^:parallel nested-section-tag-is-kept-as-rendered-test
  (let [outer (str/join "\n" ["<table id=\"1\", name=\"A\">"
                              "<table id=\"2\", name=\"B\">"
                              "</table>"
                              "</table>"])
        inner (str/join "\n" ["<table id=\"2\", name=\"B\">" "</table>"])]
    (testing "a section that holds another section opening is kept, and so is the inner one"
      (is (= outer (shorten outer [outer inner]))))
    (testing "a nested section in the history is not a description"
      (is (= inner (shorten inner [outer]))))))

(deftest ^:parallel unclosed-section-is-kept-as-rendered-test
  (let [text (str/join "\n" ["<table id=\"1\", name=\"A\">" "<table id=\"2\", name=\"B\">" "</table>"])]
    (is (= text (shorten text [(str/join "\n" ["<table id=\"2\", name=\"B\">" "</table>"])])))))

(deftest ^:parallel opening-counts-only-at-the-start-of-a-line-test
  (let [text "Text <table id=\"5\", name=\"ORDERS\">\n</table>"]
    (is (= text (shorten text [text])))))

(defn- code-block
  "A code block of `lang` with the `body` lines, the way `metabase.metabot.tmpl/code` rendered the user's SQL in the
  blocks that older conversations still replay."
  [lang & body]
  (str/join "\n" (concat [(str "```" lang)] body ["```" ""])))

(deftest ^:parallel section-in-a-code-block-is-not-a-description-test
  (let [sql-like (code-block "sql" "SELECT '" "<table id=\"5\", name=\"ORDERS\" database_id=\"1\">" "v1" "</table>" "' AS x")]
    (testing "a code block that holds a section stays as it is, also when the history holds the same text"
      (is (= sql-like (shorten sql-like [sql-like]))))
    (testing "a section after a closed code block is still read"
      (let [text (str sql-like "\n" (table 5 "ORDERS" "v1"))]
        (is (= (str sql-like "\n"
                    "Table \"ORDERS\" (ID 5): the same description as the latest one earlier in this conversation.")
               (shorten text [text])))))
    (testing "a code block that no line closes runs to the end of the text"
      (let [text (str "```\n" (table 5 "ORDERS" "v1"))]
        (is (= text (shorten text [(table 5 "ORDERS" "v1")])))))))

(deftest ^:parallel fence-line-in-the-sql-does-not-end-the-code-block-test
  (let [fake (str/join "\n" ["<table id=\"5\", name=\"ORDERS\" database_id=\"1\">" "v1" "</table>"])]
    (testing "SQL with backtick lines before a line that opens a section stays as it is"
      (doseq [fence-line ["```" "```sql" "````"]]
        (let [text (str/join "\n" ["`````sql" "SELECT '" fence-line fake "' AS x" "`````" ""])]
          (is (= text (shorten text [text]))))))
    (testing "a closing line has at least as many backticks as the opening line, and nothing else"
      (let [text (str/join "\n" ["````sql" "```" "```sql" fake "````" (table 5 "ORDERS" "v1")])]
        (is (= (str/join "\n" ["````sql" "```" "```sql" fake "````"
                               "Table \"ORDERS\" (ID 5): the same description as the latest one earlier in this conversation."])
               (shorten text [(table 5 "ORDERS" "v1")])))))))

(deftest ^:parallel section-in-a-replayed-code-block-is-not-a-description-test
  (testing "a section opening in a replayed code block does not hide the description after the block"
    (let [v1 (table 5 "ORDERS" "v1")
          v2 (table 5 "ORDERS" "v2")]
      (is (= (viewing v1)
             (shorten (viewing v1) [v1 (str (code-block "sql" "<table id=\"5\", name=\"ORDERS\">") "\n" v2)]))))))

(deftest ^:parallel backtick-line-in-a-code-element-does-not-hide-the-sections-after-it-test
  (let [v1   (table 5 "ORDERS" "v1")
        v2   (table 5 "ORDERS" "v2")
        sql  (te/code (str/join "\n" ["SELECT TOTAL, '" "```" "' AS NOTE" "FROM ORDERS"]) "sql")]
    (testing "the description after the element is the latest one, so an older equal copy goes out in full"
      (is (= (viewing v1) (shorten (viewing v1) [v1 (str sql "\n" v2)]))))
    (testing "a description after the element is shortened"
      (is (= (str sql "\n"
                  "Table \"ORDERS\" (ID 5): the same description as the latest one earlier in this conversation.")
             (shorten (str sql "\n" v1) [v1]))))
    (testing "a line that looks like a closing tag of another element does not end the element"
      (let [text (str "<code-00000000-0000-0000-0000-000000000000>\n</code-11111111-1111-1111-1111-111111111111>\n" v1)]
        (is (= text (shorten text [v1])))))))

(defn- rendered-section
  "The model or metric section that the viewing context renders for `item` for the current user."
  [item]
  (let [text (user-context/format-viewing-context {:user_is_viewing [item]})]
    (re-find #"(?s)(?m)^<(?:metabase-model|metric) id=.*?\n</(?:model|metric)>$" text)))

(deftest real-model-and-metric-sections-are-shortened-test
  (let [mp     (mt/metadata-provider)
        orders (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
    (mt/with-temp [:model/Card {model-id :id}  {:name          "Orders model"
                                                :type          :model
                                                :database_id   (mt/id)
                                                :table_id      (mt/id :orders)
                                                :dataset_query orders}
                   :model/Card {metric-id :id} {:name          "Order count"
                                                :type          :metric
                                                :database_id   (mt/id)
                                                :table_id      (mt/id :orders)
                                                :dataset_query (lib/aggregate orders (lib/count))}]
      (mt/with-current-user (mt/user->id :crowberto)
        (testing "model"
          (let [model (rendered-section {:type "model" :id model-id})]
            (is (some? model))
            (is (= (format "Model \"Orders model\" (ID %d): %s" model-id
                           "the same description as the latest one earlier in this conversation.")
                   (shorten model [model])))))
        (testing "metric"
          (let [metric (rendered-section {:type "metric" :id metric-id})]
            (is (some? metric))
            (is (= (format "Metric \"Order count\" (ID %d): %s" metric-id
                           "the same description as the latest one earlier in this conversation.")
                   (shorten metric [metric])))))))))

(deftest ^:parallel section-with-reference-does-not-shorten-complete-section-test
  (let [complete  (table 5 "ORDERS" "<related-table id=\"6\">" "45 ID number" "</related-table>")
        reference (table 5 "ORDERS" "<related-table id=\"6\">" "fields: see table 6 above</related-table>")]
    (testing "a section that refers to another resource is not equal to the complete one"
      (is (= (viewing complete) (shorten (viewing complete) [reference]))))))

(deftest viewed-tables-have-no-references-between-them-test
  (testing "ORDERS and REVIEWS both link to PRODUCTS, and only PRODUCTS has a field EAN"
    (mt/with-current-user (mt/user->id :crowberto)
      (let [text (user-context/format-viewing-context
                  {:user_is_viewing (for [viewed [:orders :reviews]]
                                      {:type "table" :id (mt/id viewed)})})]
        (is (= 2 (count (re-seq #"\bEAN\b" text))))
        (is (not (str/includes? text "see table")))))))
