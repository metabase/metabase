(ns metabase.metabot.agent.links-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.metabot.agent.links :as links]
   [metabase.metabot.query-repair-test :as query-repair-test]
   [metabase.metabot.test-util :as test-util]
   [metabase.metabot.tools.charts :as charts]
   [metabase.metabot.tools.shared :as shared]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

(defn- decode-question-url
  "Decode a `/question#<base64>` URL into its JSON-decoded pseudo-card map."
  [url]
  (-> url
      (subs (count "/question#"))
      u/decode-base64
      (json/decode+kw)))

(def ^:private strip-lib-keys query-repair-test/strip-lib-keys)
(def ^:private stripped-aggregated-query query-repair-test/stripped-aggregated-query)

(deftest ^:parallel ->frontend-query-json-rehydrated-query-test
  (testing "a structured query read back from JSON, its keywords now strings, goes out as valid MBQL 5"
    (let [query      (-> (lib/query meta/metadata-provider (meta/table-metadata :checkins))
                         (lib/aggregate (lib/count))
                         (lib/breakout (lib/with-temporal-bucket (meta/field-metadata :checkins :date) :day)))
          serialized (lib/prepare-for-serialization query)
          rehydrated (-> serialized json/encode json/decode+kw)
          sent       (links/->frontend-query rehydrated)]
      (is (= "day" (-> rehydrated :stages first :breakout first second :temporal-unit)))
      (is (= :mbql/query (:lib/type sent)))
      (is (mr/validate :metabase.lib.schema/query sent))
      (is (= (lib/aggregations serialized) (lib/aggregations sent)))
      (is (= (lib/breakouts serialized) (lib/breakouts sent))))))

(deftest ^:parallel pseudo-card->link-keeps-mbql5-temporal-filters-test
  (testing "temporal filters survive JSON serialization in the /question# hash (BOT-1972)"
    (let [date  (meta/field-metadata :checkins :date)
          query (lib/query meta/metadata-provider (meta/table-metadata :checkins))
          year  (fn [y] (lib/between date
                                     (lib/absolute-datetime (str y "-01-01") :day)
                                     (lib/absolute-datetime (str y "-12-31") :day)))]
      (doseq [[desc filter-clause] {"between with absolute-datetime bounds"
                                    (lib/between date
                                                 (lib/absolute-datetime "2025-01-01" :day)
                                                 (lib/absolute-datetime "2026-12-31" :day))
                                    "during"
                                    [:during {:lib/uuid (str (random-uuid))} (lib/ref date) "2026-07-01" :month]
                                    "or combines between filters for each year"
                                    (lib/or (year 2025) (year 2026))
                                    "and combines an equality with a during filter"
                                    (lib/and (lib/= (meta/field-metadata :checkins :user-id) 5)
                                             [:during {:lib/uuid (str (random-uuid))} (lib/ref date) "2026-07-01" :month])}
              [query-desc ->sent strip] [["MBQL 5 query" identity identity]
                                         ["MBQL 5 query stripped of its :lib/* keys" strip-lib-keys strip-lib-keys]]]
        (testing (str desc ", " query-desc)
          (let [query         (lib/filter query filter-clause)
                dataset-query (:dataset_query (decode-question-url (links/pseudo-card->link {:dataset_query (->sent query)})))]
            (is (= "mbql/query" (:lib/type dataset-query)))
            (testing "the frontend keeps the filter when it normalizes the hash"
              (is (= (strip (lib/filters query))
                     (strip (-> dataset-query lib/normalize :stages first :filters)))))))))))

(deftest ^:parallel ->frontend-query-stripped-query-with-aggregation-ref-test
  (testing "a query without :lib/* keys goes out as valid MBQL 5 with its aggregation ref pointed at the stage's only aggregation (BOT-2410)"
    (let [sent  (links/->frontend-query (stripped-aggregated-query (lib/count)))
          stage (-> sent :stages first)]
      (is (= :mbql/query (:lib/type sent)))
      (is (mr/validate :metabase.lib.schema/query sent))
      (is (= (-> stage :aggregation first second :lib/uuid)
             (-> stage :order-by first (nth 2) (nth 2))))))
  (testing "a dangling ref in the stage of a join is repaired the same way"
    (let [sent       (links/->frontend-query (query-repair-test/stripped-query-with-aggregated-join))
          join-stage (-> sent :stages first :joins first :stages first)]
      (is (= :mbql/query (:lib/type sent)))
      (is (mr/validate :metabase.lib.schema/query sent))
      (is (= (-> join-stage :aggregation first second :lib/uuid)
             (-> join-stage :order-by first (nth 2) (nth 2))))))
  (testing "goes out as the raw MBQL 5 query when the ref could mean any of several aggregations"
    ;; Normalization gives each aggregation a new uuid and the ref resolves to none of them, so the normalized query
    ;; is not valid.
    (let [stripped (stripped-aggregated-query (lib/count) (lib/sum (meta/field-metadata :venues :price)))]
      (is (= stripped (links/->frontend-query stripped))))))

(deftest ->frontend-query-logs-a-query-that-does-not-validate-test
  (testing "a query that normalizes but does not validate goes out as it came in, with a warning"
    (let [stripped (stripped-aggregated-query (lib/count) (lib/sum (meta/field-metadata :venues :price)))]
      (mt/with-log-messages-for-level [messages [metabase.metabot.agent.links :warn]]
        (is (= stripped (links/->frontend-query stripped)))
        (is (=? [{:level :warn :message (re-pattern (str "(?s).*not valid.*\\{:stages " (count (:stages stripped)) "\\}.*"))}]
                (messages)))))))

(deftest ^:parallel ->frontend-query-sends-queries-as-mbql-5-test
  (let [sql        "SELECT * FROM CHECKINS"
        native     (lib/native-query (mt/metadata-provider) sql)
        serialized (-> native lib/prepare-for-serialization json/encode json/decode+kw)
        ;; Conversation state JSON-encodes a query as a tool built it.
        persisted  (-> native json/encode json/decode+kw)
        structured (-> (lib/query meta/metadata-provider (meta/table-metadata :checkins))
                       (lib/filter (lib/between (meta/field-metadata :checkins :date)
                                                (lib/absolute-datetime "2025-01-01" :day)
                                                (lib/absolute-datetime "2025-12-31" :day))))]
    (testing "a query JSON-encoded as it was built carries its metadata provider as null"
      (is (= [:lib/metadata nil] (find persisted :lib/metadata))))
    (testing "a native query goes out as normalized MBQL 5 in each form conversation state can hold it"
      (doseq [[desc sent] {"in memory"                                      native
                           "stripped of its :lib/* keys"                    (strip-lib-keys native)
                           "after a JSON round trip of its serialized form" serialized
                           "JSON-encoded as it was built"                   persisted}]
        (testing desc
          (let [frontend-query (links/->frontend-query sent)]
            (is (= :mbql/query (:lib/type frontend-query)))
            (is (lib/native-only-query? frontend-query))
            ;; A query without `:lib/type` that does not validate goes out as it came in, so check validity itself.
            (is (mr/validate :metabase.lib.schema/query frontend-query))
            (is (= sql (lib/raw-native-query frontend-query)))
            (is (not (contains? frontend-query :lib/metadata)))))))
    (testing "a structured query with a date filter stays MBQL 5"
      (let [sent (links/->frontend-query structured)]
        (is (= :mbql/query (:lib/type sent)))
        (is (= (lib/filters structured) (-> sent :stages first :filters)))))))

(deftest ^:parallel ->frontend-query-returns-legacy-queries-unchanged-test
  (testing "a legacy query, from a conversation older than Metabot's MBQL 5 queries, goes out as it came in"
    (doseq [legacy [{:database (meta/id) :type :native :native {:query "SELECT 1"}}
                    {:database (meta/id) :type "native" :native {:query "SELECT 1"}}]]
      (is (= legacy (links/->frontend-query legacy))))))

(deftest ^:parallel ->frontend-query-native-query-keeps-parameters-and-template-tags-test
  (let [sql    "SELECT * FROM CHECKINS WHERE USER_ID = {{user_id}}"
        native (lib/native-query meta/metadata-provider sql)]
    (testing "a native query keeps its :parameters"
      (let [parameters [{:id     "user-id"
                         :type   :category
                         :target [:variable [:template-tag "user_id"]]
                         :value  [5]}]]
        (is (= parameters
               (:parameters (links/->frontend-query (assoc native :parameters parameters)))))))
    (testing "a native query keeps its template tags through a JSON round trip"
      (let [sent (links/->frontend-query (-> native lib/prepare-for-serialization json/encode json/decode+kw))]
        (is (= ["user_id"] (map :name (lib/template-tags sent))))
        (is (= (lib/template-tags native) (lib/template-tags sent)))
        (is (= sql (lib/raw-native-query sent)))))))

(deftest ^:parallel ->frontend-query-keeps-parameters-test
  (testing "a structured query keeps its :parameters in the /question# link and in the chart data part"
    (let [parameters [{:id     "checkins-month"
                       :type   :date/month-year
                       :target [:dimension [:field (meta/id :checkins :date) nil]]
                       :value  "2014-07"}]
          query      (assoc (lib/query meta/metadata-provider (meta/table-metadata :checkins))
                            :parameters parameters)
          expected   (json/decode+kw (json/encode parameters))]
      (testing "in the link"
        (is (= expected
               (-> (links/pseudo-card->link {:dataset_query query})
                   decode-question-url
                   :dataset_query
                   :parameters))))
      (testing "in the chart data part"
        (is (= expected
               (-> (binding [shared/*memory-atom* (atom {:state {:queries {"q-1" query}}})]
                     (test-util/call-tool charts/create-chart-tool {:data_source  {:query_id "q-1"}
                                                                    :viz_settings {:chart_type "table"}
                                                                    :title        "Check-ins in July"
                                                                    :description  "Check-ins during July 2014."}))
                   (get-in [:data-parts 0 :data :query :query :parameters])
                   json/encode
                   json/decode+kw)))))))

(deftest ^:parallel resolve-chart-link-lib-type-less-query-test
  (testing "a chart link resolves to an MBQL 5 /question# URL even when the query has no :lib/type"
    (let [chart-id     "chart-fe-1"
          fe-query     (strip-lib-keys (lib.tu/venues-query))
          charts-state {chart-id {:chart_id               chart-id
                                  :queries                [fe-query]
                                  :visualization_settings {:chart_type :bar}}}
          result       (links/resolve-metabase-uri (str "metabase://chart/" chart-id) {} charts-state)
          decoded      (decode-question-url result)]
      (is (str/starts-with? result "/question#"))
      (testing "the decoded dataset_query is normalized MBQL 5"
        (is (= "mbql/query" (get-in decoded [:dataset_query :lib/type])))
        (is (some? (get-in decoded [:dataset_query :database])))
        (is (= (:stages (strip-lib-keys fe-query))
               (:stages (strip-lib-keys (:dataset_query decoded)))))))))

;;; resolve-metabase-uri tests

(deftest ^:parallel resolve-metabase-uri-query-links-test
  (testing "resolves query links"
    (let [query-id      "abc-123"
          query         (lib.tu/venues-query)
          queries-state {query-id query}
          charts-state  {}
          result        (links/resolve-metabase-uri "metabase://query/abc-123" queries-state charts-state)]
      (is (string? result))
      (is (str/starts-with? result "/question#")))))

(deftest ^:parallel resolve-metabase-uri-query-link-produces-renderable-pseudo-card-test
  (testing "decoded /question# hash from a query link is a pseudo card the frontend can render"
    (let [query-id      "abc-123"
          query         (lib.tu/venues-query)
          result        (links/resolve-metabase-uri "metabase://query/abc-123" {query-id query} {})
          decoded       (decode-question-url result)]
      (testing "dataset_query is populated so the query can be executed"
        (is (map? (:dataset_query decoded)))
        (is (some? (get-in decoded [:dataset_query :database]))))
      (testing "type and visualization_settings are present so renderers like `getAlertType` don't crash"
        (is (= "question" (:type decoded)))
        (is (= {} (:visualization_settings decoded)))))))

(deftest ^:parallel resolve-metabase-uri-missing-query-test
  (testing "returns nil for missing query"
    (let [result (links/resolve-metabase-uri "metabase://query/missing" {} {})]
      (is (nil? result)))))

(deftest ^:parallel resolve-metabase-uri-entity-links-test
  (testing "resolves entity links"
    (is (= "/model/123" (links/resolve-metabase-uri "metabase://model/123" {} {})))
    (is (= "/metric/456" (links/resolve-metabase-uri "metabase://metric/456" {} {})))
    (is (= "/dashboard/789" (links/resolve-metabase-uri "metabase://dashboard/789" {} {})))
    (is (= "/document/303" (links/resolve-metabase-uri "metabase://document/303" {} {})))
    (is (= "/question/101" (links/resolve-metabase-uri "metabase://question/101" {} {})))
    (is (= "/data-studio/transforms/202" (links/resolve-metabase-uri "metabase://transform/202" {} {})))))

(deftest ^:parallel resolve-links-unknown-question-id-shows-link-text-test
  (testing "an unknown ID that is no card ID leaves only the link text, so no dead or wrong link reaches the user"
    (is (= "Failed charges"
           (links/resolve-links "[Failed charges](metabase://question/TQVDPycvL8DIo3fryAgS0)" {} {} (atom {}))))))

(deftest ^:parallel resolve-metabase-uri-every-entity-type-test
  (let [query {:database 1 :lib/type :mbql.stage/native}
        chart {:queries [query] :visualization_settings {:chart_type "bar"}}]
    (doseq [[entity-type path] [["question" "/question"]
                                ["model" "/model"]
                                ["metric" "/metric"]
                                ["dashboard" "/dashboard"]
                                ["document" "/document"]
                                ["table" "/table"]
                                ["transform" "/data-studio/transforms"]]
            :let [resolve-id (fn [id & [queries charts]]
                               (links/resolve-metabase-uri (str "metabase://" entity-type "/" id) queries charts))]]
      (testing entity-type
        (testing "a numeric ID stays an entity link, also when a chart seeded from that entity has the ID"
          (is (= (str path "/157") (resolve-id "157")))
          (is (= (str path "/157") (resolve-id "157" {} {"157" chart}))))
        (testing "a slug, a sub-path, or a query string resolves to the page of the numeric ID"
          (doseq [id ["157-orders-by-month" "157/fields" "157/sources?page=2" "157?page=2" "157#tab"]]
            (is (= (str path "/157") (resolve-id id)) id)))
        (testing "the ID of a query or a chart from this conversation opens it"
          (doseq [id ["TQVDPycvL8DIo3fryAgS0" "3QVDPycvL8DIo3fryAgS0" "12-abcdefghijklmnopq"
                      "12345678-9abc-def0-1234-56789abcdef0"]]
            (is (str/starts-with? (resolve-id id {id query}) "/question#") id)
            (is (str/starts-with? (resolve-id id {} {id chart}) "/question#") id)))
        (testing "an unknown ID that is not numeric does not resolve, because the frontend reads a leading digit as the ID"
          (doseq [id ["TQVDPycvL8DIo3fryAgS0" "3QVDPycvL8DIo3fryAgS0" "12-VDPycvL8DIo3fryAg" "card__157"
                      "12345678-9abc-def0-1234-56789abcdef0"]]
            (is (nil? (resolve-id id)) id)))
        (testing "a slug made only of hex groups that do not form a canonical UUID stays a slug"
          (is (= (str path "/157") (resolve-id "157-bad-cafe-dead-beef"))))))))

(deftest ^:parallel resolve-metabase-uri-table-link-test
  (testing "resolves table links to the table page"
    (is (= (str "/table/" (mt/id :venues))
           (links/resolve-metabase-uri (str "metabase://table/" (mt/id :venues)) {} {})))))

(deftest resolve-metabase-uri-measure-link-test
  (let [mp (mt/metadata-provider)]
    (mt/with-temp [:model/Measure {measure-id :id} {:name       "Venue Count"
                                                    :definition (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                                    (lib/aggregate (lib/count)))}]
      (testing "resolves measure links to the measure's Data Studio page"
        (is (= (str "/data-studio/library/tables/" (mt/id :venues) "/measures/" measure-id)
               (links/resolve-metabase-uri (str "metabase://measure/" measure-id) {} {}))))))
  (testing "returns nil for non-existent or malformed measure ids"
    (is (nil? (links/resolve-metabase-uri "metabase://measure/999999999" {} {})))
    (is (nil? (links/resolve-metabase-uri "metabase://measure/abc" {} {})))))

(deftest resolve-metabase-uri-segment-link-test
  (let [mp (mt/metadata-provider)]
    (mt/with-temp [:model/Segment {segment-id :id} {:name       "Cheap Venues"
                                                    :definition (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                                    (lib/filter (lib/< (lib.metadata/field mp (mt/id :venues :price)) 2)))}]
      (testing "resolves segment links to an ad-hoc question filtered by the segment"
        (is (= (str "/question#?db=" (mt/id) "&table=" (mt/id :venues) "&segment=" segment-id)
               (links/resolve-metabase-uri (str "metabase://segment/" segment-id) {} {}))))))
  (testing "returns nil for non-existent segment"
    (is (nil? (links/resolve-metabase-uri "metabase://segment/999999999" {} {})))))

(defn- insert-measures-and-segments!
  "Insert `n` measures and `n` segments over the venues and checkins tables and return their IDs."
  [n]
  (let [mp     (mt/metadata-provider)
        tables (take n (cycle [(mt/id :venues) (mt/id :checkins)]))
        query  #(lib/query mp (lib.metadata/table mp %))]
    {:measure-ids (vec (for [table-id tables]
                         (first (t2/insert-returning-pks! :model/Measure
                                                          {:name       "Count"
                                                           :creator_id (mt/user->id :rasta)
                                                           :definition (lib/aggregate (query table-id) (lib/count))}))))
     :segment-ids (vec (for [table-id tables]
                         (first (t2/insert-returning-pks! :model/Segment
                                                          {:name       "All"
                                                           :creator_id (mt/user->id :rasta)
                                                           :definition (lib/filter (query table-id) (lib/= 1 1))}))))}))

(defn- measure-and-segment-links-text
  "A markdown text with a link to each of `measure-ids` and `segment-ids`."
  [measure-ids segment-ids]
  (str/join " " (concat (map #(str "[m" % "](metabase://measure/" % ")") measure-ids)
                        (map #(str "[s" % "](metabase://segment/" % ")") segment-ids))))

(deftest resolve-links-reads-measures-and-segments-once-test
  (mt/with-model-cleanup [:model/Measure :model/Segment]
    (let [{:keys [measure-ids segment-ids]} (insert-measures-and-segments! 6)
          text-count  (fn [n]
                        (let [text (measure-and-segment-links-text (take n measure-ids) (take n segment-ids))]
                          (t2/with-call-count [calls]
                            (links/resolve-links text {} {} (atom {}))
                            (links/resolve-slack-links (str/replace text #"\[([^\]]*)\]\(([^)]*)\)" "<$2|$1>")
                                                       {} {} (atom {}))
                            (calls))))]
      (text-count 2)
      (let [two-count (text-count 2)]
        (is (pos? two-count))
        (is (= two-count (text-count 6)))))))

(deftest resolve-links-measure-and-segment-urls-test
  (mt/with-model-cleanup [:model/Measure :model/Segment]
    (let [{[m1 m2] :measure-ids [s1 s2] :segment-ids} (insert-measures-and-segments! 2)
          links [[(str "metabase://measure/" m1) (str "/data-studio/library/tables/" (mt/id :venues) "/measures/" m1)]
                 [(str "metabase://measure/" m2) (str "/data-studio/library/tables/" (mt/id :checkins) "/measures/" m2)]
                 [(str "metabase://segment/" s1) (str "/question#?db=" (mt/id) "&table=" (mt/id :venues) "&segment=" s1)]
                 [(str "metabase://segment/" s2) (str "/question#?db=" (mt/id) "&table=" (mt/id :checkins) "&segment=" s2)]
                 ["metabase://measure/999999999" nil]
                 ["metabase://segment/999999999" nil]
                 ["metabase://measure/abc" nil]
                 [(str "metabase://measure/" m1 "-count") nil]
                 [(str "metabase://table/" (mt/id :venues)) (str "/table/" (mt/id :venues))]
                 ["metabase://question/12" "/question/12"]]]
      (testing "markdown links"
        (is (= (str/join "\n" (concat (map-indexed (fn [i [_ url]] (if url (str "[l" i "](" url ")") (str "l" i))) links)
                                      ["[x](https://example.com)"]))
               (links/resolve-links (str/join "\n" (concat (map-indexed (fn [i [uri]] (str "[l" i "](" uri ")")) links)
                                                           ["[x](https://example.com)"]))
                                    {} {} (atom {})))))
      (testing "Slack links"
        (mt/with-temporary-setting-values [site-url "https://metabase.example.com"]
          (is (= (str/join " " (map (fn [[_ url]] (if url (str "<https://metabase.example.com" url "|x>") "x")) links))
                 (links/resolve-slack-links (str/join " " (map (fn [[uri]] (str "<" uri "|x>")) links))
                                            {} {} (atom {})))))))))

(deftest ^:parallel resolve-metabase-uri-unknown-entity-type-test
  (testing "returns nil for unknown entity types"
    (is (nil? (links/resolve-metabase-uri "metabase://unknown/123" {} {}))))
  (testing "an unknown entity type does not open a query from this conversation"
    (is (nil? (links/resolve-metabase-uri "metabase://collection/q1"
                                          {"q1" {:database 1 :lib/type :mbql.stage/native}}
                                          {})))))

(deftest ^:parallel resolve-metabase-uri-non-metabase-uris-test
  (testing "returns nil for non-metabase URIs"
    (is (nil? (links/resolve-metabase-uri "https://example.com" {} {})))
    (is (nil? (links/resolve-metabase-uri "/question/123" {} {})))))

(deftest ^:parallel resolve-metabase-uri-missing-entity-ids-test
  (testing "returns nil for missing entity IDs"
    (is (nil? (links/resolve-metabase-uri "metabase://model/" {} {})))
    (is (nil? (links/resolve-metabase-uri "metabase://metric/" {} {})))
    (is (nil? (links/resolve-metabase-uri "metabase://query/" {} {})))))

(deftest ^:parallel resolve-metabase-uri-chart-links-test
  (testing "resolves chart links using chart state"
    (let [query-id      "query-abc"
          chart-id      "chart-123"
          query         (lib.tu/venues-query)
          queries-state {query-id query}
          charts-state  {chart-id {:chart_id chart-id :queries [query] :visualization_settings {:chart_type :bar}}}
          result (links/resolve-metabase-uri "metabase://chart/chart-123" queries-state charts-state)]
      (is (string? result))
      (is (str/starts-with? result "/question#")))))

(deftest ^:parallel resolve-metabase-uri-chart-link-column-settings-test
  (let [query    (lib.tu/venues-query)
        settings {"[\"name\",\"count\"]" {:number_style "percent" :decimals 1}}
        card     (fn [chart]
                   (decode-question-url (links/resolve-metabase-uri "metabase://chart/c-1" {} {"c-1" chart})))]
    (testing "a chart link carries the chart's column settings"
      (is (=? {:display                "bar"
               :visualization_settings {:column_settings {(keyword "[\"name\",\"count\"]")
                                                          {:number_style "percent" :decimals 1}}}}
              (card {:queries [query] :visualization_settings {:chart_type :bar :column_settings settings}}))))
    (testing "a chart without them links with empty settings, as before"
      (is (= {} (:visualization_settings (card {:queries [query] :visualization_settings {:chart_type :bar}})))))
    (testing "a chart whose type the frontend picks links without a display, so the frontend picks it again"
      (let [linked (card {:queries [query] :visualization_settings {:chart_type nil :column_settings settings}})]
        (is (not (contains? linked :display)))
        (is (not (:displayIsLocked linked)))))))

(deftest ^:parallel resolve-metabase-uri-chart-fallback-to-query-test
  (testing "falls back to query when chart link uses query ID"
    ;; LLM sometimes uses metabase://chart/ when it should use metabase://query/
    (let [query-id      "qp_6a8c1d99-6f46-4ebb-9b7e-2fcad97a7f1c"
          query         (lib.tu/venues-query)
          queries-state {query-id query}
          charts-state  {}
          result (links/resolve-metabase-uri (str "metabase://chart/" query-id) queries-state charts-state)]
      (is (string? result))
      (is (str/starts-with? result "/question#")))))

;;; resolve-links tests

(deftest ^:parallel resolve-links-markdown-test
  (testing "resolves metabase:// links in markdown"
    (let [query-id "test-query"
          query (lib.tu/venues-query)
          queries-state {query-id query}
          charts-state {}
          text "Check out [My Results](metabase://query/test-query) for details."
          result (links/resolve-links text queries-state charts-state (atom {}))]
      (is (str/includes? result "[My Results](/question#"))
      (is (not (str/includes? result "metabase://"))))))

(deftest ^:parallel resolve-links-preserves-non-metabase-test
  (testing "preserves non-metabase links"
    (let [text "Visit [Google](https://google.com) for more."
          result (links/resolve-links text {} {} (atom {}))]
      (is (= text result)))))

(deftest ^:parallel resolve-links-multiple-test
  (testing "handles multiple links"
    (let [text "[Model](metabase://model/1) and [Metric](metabase://metric/2)"
          result (links/resolve-links text {} {} (atom {}))]
      (is (str/includes? result "[Model](/model/1)"))
      (is (str/includes? result "[Metric](/metric/2)")))))

(deftest ^:parallel resolve-links-no-links-test
  (testing "handles text without links"
    (let [text "Just some plain text"
          result (links/resolve-links text {} {} (atom {}))]
      (is (= text result)))))

;;; process-part-links tests

(deftest ^:parallel process-part-links-text-parts-test
  (testing "processes text parts"
    (let [part {:type :text :text "[Link](metabase://model/123)"}
          result (links/process-part-links part {} {} (atom {}))]
      (is (= :text (:type result)))
      (is (= "[Link](/model/123)" (:text result))))))

(deftest ^:parallel process-part-links-non-text-parts-test
  (testing "leaves non-text parts unchanged"
    (let [part {:type :tool-input :function "search" :arguments {:query "test"}}
          result (links/process-part-links part {} {} (atom {}))]
      (is (= part result)))))

;;; process-parts-links tests

(deftest ^:parallel process-parts-links-test
  (testing "processes all parts"
    (let [parts [{:type :text :text "[A](metabase://model/1)"}
                 {:type :tool-input :function "search"}
                 {:type :text :text "[B](metabase://metric/2)"}]
          result (links/process-parts-links parts {} {} (atom {}))]
      (is (= 3 (count result)))
      (is (= "[A](/model/1)" (-> result first :text)))
      (is (= {:type :tool-input :function "search"} (second result)))
      (is (= "[B](/metric/2)" (-> result (nth 2) :text))))))

;;; resolve-links-xf tests

(deftest ^:parallel resolve-links-xf-processes-text-parts-test
  (testing "transducer processes text parts"
    (let [parts [{:type :text :text "[A](metabase://model/1)"}
                 {:type :tool-input :function "search"}
                 {:type :text :text "[B](metabase://metric/2)"}]
          result (into [] (links/resolve-links-xf {} {} (atom {})) parts)]
      (is (= 3 (count result)))
      (is (= "[A](/model/1)" (-> result first :text)))
      (is (= {:type :tool-input :function "search"} (second result)))
      (is (= "[B](/metric/2)" (-> result (nth 2) :text))))))

(deftest ^:parallel resolve-links-xf-with-transduce-test
  (testing "transducer works with transduce"
    (let [query-id "q1"
          query (lib.tu/venues-query)
          queries-state {query-id query}
          parts [{:type :text :text "[Query](metabase://query/q1)"}]
          result (transduce (links/resolve-links-xf queries-state {} (atom {}))
                            conj
                            []
                            parts)]
      (is (= 1 (count result)))
      (is (str/starts-with? (-> result first :text) "[Query](/question#")))))

(deftest ^:parallel resolve-links-xf-composes-test
  (testing "transducer composes with other transducers"
    (let [parts [{:type :text :text "[A](metabase://model/1)"}
                 {:type :text :text "[B](metabase://model/2)"}
                 {:type :tool-input :function "search"}]
          result (into []
                       (comp (links/resolve-links-xf {} {} (atom {}))
                             (filter #(= :text (:type %))))
                       parts)]
      (is (= 2 (count result)))
      (is (= "[A](/model/1)" (-> result first :text)))
      (is (= "[B](/model/2)" (-> result second :text))))))

(deftest ^:parallel resolve-links-xf-nil-state-test
  (testing "transducer handles nil state maps"
    (let [parts [{:type :text :text "[Link](metabase://model/123)"}]
          result (into [] (links/resolve-links-xf nil nil (atom {})) parts)]
      (is (= "[Link](/model/123)" (-> result first :text))))))

;;; Nil handling tests - important for robustness against LLM edge cases

(deftest ^:parallel resolve-metabase-uri-nil-uri-test
  (testing "handles nil URI gracefully"
    (is (nil? (links/resolve-metabase-uri nil {} {})))))

(deftest ^:parallel resolve-metabase-uri-empty-string-test
  (testing "handles empty string URI"
    (is (nil? (links/resolve-metabase-uri "" {} {})))))

(deftest ^:parallel resolve-metabase-uri-nil-state-maps-test
  (testing "handles nil queries-state and charts-state"
    (is (= "/model/123" (links/resolve-metabase-uri "metabase://model/123" nil nil)))
    (is (= "/metric/456" (links/resolve-metabase-uri "metabase://metric/456" nil nil)))))

(deftest ^:parallel resolve-links-nil-text-test
  (testing "handles nil text gracefully"
    (let [result (links/resolve-links nil {} {} (atom {}))]
      (is (nil? result)))))

(deftest ^:parallel resolve-links-text-without-links-test
  (testing "handles text with nil URL in regex capture groups"
    (let [text "Some text without links"
          result (links/resolve-links text {} {} (atom {}))]
      (is (= text result)))))

(deftest ^:parallel resolve-links-empty-text-test
  (testing "handles empty text"
    (let [result (links/resolve-links "" {} {} (atom {}))]
      (is (= "" result)))))

(deftest ^:parallel resolve-links-nil-state-maps-test
  (testing "handles nil state maps"
    (let [text "[Link](metabase://model/123)"
          result (links/resolve-links text nil nil (atom {}))]
      (is (str/includes? result "[Link](/model/123)")))))

;;; process-part-links edge cases

(deftest ^:parallel process-part-links-nil-text-test
  (testing "handles part with nil text"
    (let [part {:type :text :text nil}
          result (links/process-part-links part {} {} (atom {}))]
      (is (= :text (:type result)))
      (is (nil? (:text result))))))

(deftest ^:parallel process-part-links-empty-text-test
  (testing "handles part with empty text"
    (let [part {:type :text :text ""}
          result (links/process-part-links part {} {} (atom {}))]
      (is (= :text (:type result)))
      (is (= "" (:text result))))))

(deftest ^:parallel process-part-links-missing-type-test
  (testing "handles part without :type key"
    (let [part {:text "[Link](metabase://model/1)"}
          result (links/process-part-links part {} {} (atom {}))]
      ;; Should return unchanged since :type is not :text
      (is (= part result)))))

(deftest ^:parallel process-part-links-tool-output-test
  (testing "handles tool-output parts (should not process links)"
    (let [part {:type :tool-output :id "test-123" :result {:data "test"}}
          result (links/process-part-links part {} {} (atom {}))]
      (is (= part result)))))

;;; chart-link-resolution tests

(deftest ^:parallel chart-link-resolves-with-state-test
  (testing "resolves chart links correctly with state"
    (let [query-id      "q-abc-123"
          chart-id      "chart-xyz-789"
          query         (lib.tu/venues-query)
          queries-state {query-id query}
          charts-state  {chart-id {:chart_id chart-id :queries [query] :visualization_settings {:chart-type :bar}}}
          result        (links/resolve-metabase-uri (str "metabase://chart/" chart-id) queries-state charts-state)]
      (is (string? result))
      (is (str/starts-with? result "/question#")))))

(deftest ^:parallel chart-link-nil-when-not-found-test
  (testing "chart link returns nil when chart not found and no query fallback"
    (let [result (links/resolve-metabase-uri "metabase://chart/nonexistent" {} {})]
      (is (nil? result)))))

(deftest ^:parallel chart-link-falls-back-to-query-test
  (testing "chart link falls back to query when chart-id matches query-id"
    (let [query-id      "shared-id-123"
          query         (lib.tu/venues-query)
          queries-state {query-id query}
          charts-state  {}
          result        (links/resolve-metabase-uri (str "metabase://chart/" query-id) queries-state charts-state)]
      (is (string? result))
      (is (str/starts-with? result "/question#")))))

(deftest ^:parallel chart-link-missing-query-in-chart-state-test
  (testing "chart link resolution with missing query-id in chart state"
    ;; Chart exists but references a query that doesn't exist
    (let [charts-state {"chart-1" {:query-id "missing-query" :chart-type :line}}
          result       (links/resolve-metabase-uri "metabase://chart/chart-1" {} charts-state)]
      ;; Should return nil since the underlying query can't be resolved
      (is (nil? result)))))

;;; query-link-resolution tests

(deftest ^:parallel query-link-valid-query-test
  (testing "resolves query links with valid query in state"
    (let [query-id      "test-query-id"
          query         (lib.tu/venues-query)
          queries-state {query-id query}
          result        (links/resolve-metabase-uri (str "metabase://query/" query-id) queries-state {})]
      (is (string? result))
      (is (str/starts-with? result "/question#")))))

(deftest ^:parallel query-link-missing-query-test
  (testing "returns nil for missing query"
    (is (nil? (links/resolve-metabase-uri "metabase://query/nonexistent" {} {})))))

(deftest ^:parallel query-link-complex-nested-structure-test
  (testing "handles query with complex nested structure"
    (let [query-id      "complex-query"
          query         (-> (lib.tu/venues-query)
                            (lib/join (-> (lib/join-clause (meta/table-metadata :categories))
                                          (lib/with-join-fields :all)))
                            (lib/filter (lib/= (meta/field-metadata :venues :name) "test")))
          queries-state {query-id query}
          result        (links/resolve-metabase-uri (str "metabase://query/" query-id) queries-state {})]
      (is (string? result))
      (is (str/starts-with? result "/question#")))))

;;; multiple-links tests

(deftest ^:parallel multiple-different-link-types-test
  (testing "processes multiple different link types in same text"
    (let [query-id "q1"
          query (lib.tu/venues-query)
          queries-state {query-id query}
          text "See [Model](metabase://model/1), [Metric](metabase://metric/2), and [Query](metabase://query/q1)"
          result (links/resolve-links text queries-state {} (atom {}))]
      (is (str/includes? result "[Model](/model/1)"))
      (is (str/includes? result "[Metric](/metric/2)"))
      (is (str/includes? result "/question#")))))

(deftest ^:parallel preserves-text-between-links-test
  (testing "preserves text between links"
    (let [text "Start [A](metabase://model/1) middle [B](metabase://model/2) end"
          result (links/resolve-links text {} {} (atom {}))]
      (is (str/includes? result "Start "))
      (is (str/includes? result " middle "))
      (is (str/includes? result " end")))))

;;; special-characters tests

(deftest ^:parallel link-text-with-special-characters-test
  (testing "handles link text with special characters"
    (let [text   "[Link with (parens)](metabase://model/1)"
          result (links/resolve-links text {} {} (atom {}))]
      ;; Markdown parser should handle this - may or may not match depending on regex
      (is (string? result)))))

(deftest ^:parallel uuid-entity-ids-test
  (testing "handles entity IDs that look like UUIDs"
    (let [query-id      "550e8400-e29b-41d4-a716-446655440000"
          query         (lib.tu/venues-query)
          queries-state {query-id query}
          result        (links/resolve-metabase-uri (str "metabase://query/" query-id) queries-state {})]
      (is (string? result)))))

(deftest ^:parallel nano-id-entity-ids-test
  (testing "handles nano-id style identifiers"
    (let [query-id      "puL95JSvym3k23W1UUuog"
          query         (lib.tu/venues-query)
          queries-state {query-id query}
          result        (links/resolve-metabase-uri (str "metabase://query/" query-id) queries-state {})]
      (is (string? result)))))

;;; Link registry recording tests

(deftest ^:parallel resolve-links-records-entity-links-in-registry-test
  (testing "records resolved entity links in registry atom"
    (let [registry (atom {})
          text     "[Model](metabase://model/123) and [Metric](metabase://metric/456)"
          _result  (links/resolve-links text {} {} registry)]
      (is (= {"/model/123"  "metabase://model/123"
              "/metric/456" "metabase://metric/456"}
             @registry)))))

(deftest ^:parallel resolve-links-records-query-links-in-registry-test
  (testing "records resolved query links in registry atom"
    (let [registry      (atom {})
          query-id      "q1"
          queries-state {query-id (lib.tu/venues-query)}
          result        (links/resolve-links "[Results](metabase://query/q1)" queries-state {} registry)
          resolved-url  (second (re-find #"\[Results\]\((/question#[^)]+)\)" result))]
      (is (= 1 (count @registry)))
      (is (= "metabase://query/q1" (get @registry resolved-url))))))

(deftest ^:parallel resolve-links-records-dashboard-transform-links-test
  (testing "records dashboard and transform links"
    (let [registry (atom {})
          text     "[Dash](metabase://dashboard/10) [Tx](metabase://transform/30)"
          _result  (links/resolve-links text {} {} registry)]
      (is (= {"/dashboard/10"              "metabase://dashboard/10"
              "/data-studio/transforms/30" "metabase://transform/30"}
             @registry)))))

(deftest ^:parallel resolve-links-does-not-record-failed-resolutions-test
  (testing "does not record failed resolutions"
    (let [registry (atom {})
          text     "[Missing](metabase://query/nonexistent)"
          _result  (links/resolve-links text {} {} registry)]
      (is (empty? @registry)))))

(deftest ^:parallel resolve-links-does-not-record-non-metabase-links-test
  (testing "does not record non-metabase links"
    (let [registry (atom {})
          text     "[Google](https://google.com)"
          _result  (links/resolve-links text {} {} registry)]
      (is (empty? @registry)))))

;;; invert-links tests

(deftest ^:parallel invert-links-replaces-resolved-urls-test
  (testing "replaces resolved URLs with original metabase URIs"
    (let [registry {"/model/123"  "metabase://model/123"
                    "/metric/456" "metabase://metric/456"}
          text     "[Model](/model/123) and [Metric](/metric/456)"]
      (is (= "[Model](metabase://model/123) and [Metric](metabase://metric/456)"
             (links/invert-links text registry))))))

(deftest ^:parallel invert-links-unchanged-for-empty-registry-test
  (testing "returns text unchanged for empty registry"
    (let [text "some text with [Link](/model/123)"]
      (is (= text (links/invert-links text {})))
      (is (= text (links/invert-links text nil))))))

(deftest ^:parallel invert-links-nil-input-test
  (testing "returns non-string input unchanged"
    (is (nil? (links/invert-links nil {"/a" "b"})))))

(deftest ^:parallel invert-links-no-matching-entries-test
  (testing "handles registry entries that don't match text"
    (let [text "no links here"]
      (is (= text
             (links/invert-links text {"/model/999" "metabase://model/999"}))))))

(deftest ^:parallel invert-links-base64-with-regex-special-chars-test
  (testing "handles base64 URLs with regex-special characters"
    (let [resolved "/question#eyJkYXRhc2V0X3F1ZXJ5Ijp7fX0="
          original "metabase://query/q1"
          registry {resolved original}
          text     (str "[Results](" resolved ")")]
      (is (= "[Results](metabase://query/q1)"
             (links/invert-links text registry))))))

(deftest ^:parallel invert-links-only-replaces-inside-markdown-links-test
  (testing "does not replace URLs that appear outside of markdown link syntax"
    (let [registry {"/model/123" "metabase://model/123"}
          text     "Visit /model/123 or see [Model](/model/123) for details"]
      (is (= "Visit /model/123 or see [Model](metabase://model/123) for details"
             (links/invert-links text registry))))))

;;; Round-trip tests

(deftest ^:parallel round-trip-entity-links-test
  (testing "round-trip: resolve then invert returns original text for entity links"
    (let [original "[Model](metabase://model/123) and [Dashboard](metabase://dashboard/456)"
          registry (atom {})
          resolved (links/resolve-links original {} {} registry)
          inverted (links/invert-links resolved @registry)]
      (is (= original inverted)))))

(deftest ^:parallel round-trip-query-links-test
  (testing "round-trip: resolve then invert for query links"
    (let [query-id      "q1"
          queries-state {query-id (lib.tu/venues-query)}
          original      "[Results](metabase://query/q1)"
          registry      (atom {})
          resolved      (links/resolve-links original queries-state {} registry)
          inverted      (links/invert-links resolved @registry)]
      (is (= original inverted)))))

(deftest ^:parallel round-trip-mixed-link-types-test
  (testing "round-trip: mixed link types including table"
    (let [query-id      "q1"
          queries-state {query-id (lib.tu/venues-query)}
          table-id      (mt/id :venues)
          original      (str "See [Model](metabase://model/1), "
                             "[Query](metabase://query/q1), and "
                             "[Table](metabase://table/" table-id ")")
          registry      (atom {})
          resolved      (links/resolve-links original queries-state {} registry)
          inverted      (links/invert-links resolved @registry)]
      (is (= original inverted)))))

;;; Slack link resolution tests

(deftest resolve-slack-links-entity-links-test
  (testing "resolves Slack-format metabase:// entity links"
    (mt/with-temporary-setting-values [site-url "https://metabase.example.com"]
      (is (= "<https://metabase.example.com/model/123|My Model>"
             (links/resolve-slack-links "<metabase://model/123|My Model>" {} {} (atom {}))))
      (is (= "<https://metabase.example.com/dashboard/456>"
             (links/resolve-slack-links "<metabase://dashboard/456>" {} {} (atom {})))))))

(deftest resolve-slack-links-query-links-test
  (testing "resolves Slack-format metabase://query links"
    (mt/with-temporary-setting-values [site-url "https://metabase.example.com"]
      (let [query   (lib.tu/venues-query)
            result  (links/resolve-slack-links "<metabase://query/q1|Results>" {"q1" query} {} (atom {}))]
        (is (str/starts-with? result "<https://metabase.example.com/question#"))
        (is (str/ends-with? result "|Results>"))))))

(deftest resolve-slack-links-multiple-test
  (testing "resolves multiple Slack-format links"
    (mt/with-temporary-setting-values [site-url "https://mb.test"]
      (is (= "<https://mb.test/model/1|Model A> and <https://mb.test/metric/2|Metric B>"
             (links/resolve-slack-links "<metabase://model/1|Model A> and <metabase://metric/2|Metric B>" {} {} (atom {})))))))

(deftest ^:parallel resolve-slack-links-unresolvable-test
  (testing "falls back to link text for unresolvable Slack link"
    (is (= "My Query"
           (links/resolve-slack-links "<metabase://query/unknown|My Query>" {} {} (atom {})))))
  (testing "falls back to URL for unresolvable Slack link without text"
    (is (= "metabase://query/unknown"
           (links/resolve-slack-links "<metabase://query/unknown>" {} {} (atom {}))))))

(deftest ^:parallel resolve-slack-links-no-links-test
  (testing "passes through text without Slack links"
    (is (= "plain text" (links/resolve-slack-links "plain text" {} {} (atom {}))))
    (is (= "x < y" (links/resolve-slack-links "x < y" {} {} (atom {}))))))

;;; Slack link registry recording tests

(deftest resolve-slack-links-records-entity-links-in-registry-test
  (testing "records resolved Slack entity links in registry atom"
    (mt/with-temporary-setting-values [site-url "https://metabase.example.com"]
      (let [registry (atom {})
            _result  (links/resolve-slack-links "<metabase://model/123|My Model> and <metabase://metric/456>"
                                                {} {} registry)]
        (is (= {"https://metabase.example.com/model/123"  "metabase://model/123"
                "https://metabase.example.com/metric/456" "metabase://metric/456"}
               @registry))))))

(deftest resolve-slack-links-records-query-links-in-registry-test
  (testing "records resolved Slack query links in registry atom"
    (mt/with-temporary-setting-values [site-url "https://metabase.example.com"]
      (let [registry (atom {})
            query    (lib.tu/venues-query)
            result   (links/resolve-slack-links "<metabase://query/q1|Results>" {"q1" query} {} registry)
            url      (second (re-find #"<([^|>]+)" result))]
        (is (= 1 (count @registry)))
        (is (= "metabase://query/q1" (get @registry url)))))))

(deftest ^:parallel resolve-slack-links-does-not-record-failed-resolutions-test
  (testing "does not record failed Slack resolutions"
    (let [registry (atom {})
          _result  (links/resolve-slack-links "<metabase://query/nonexistent|Missing>" {} {} registry)]
      (is (empty? @registry)))))

;;; invert-slack-links tests

(deftest ^:parallel invert-slack-links-replaces-resolved-urls-test
  (testing "replaces resolved absolute URLs with original metabase URIs"
    (let [registry {"https://metabase.example.com/model/123"  "metabase://model/123"
                    "https://metabase.example.com/metric/456" "metabase://metric/456"}
          text     "<https://metabase.example.com/model/123|Model> and <https://metabase.example.com/metric/456|Metric>"]
      (is (= "<metabase://model/123|Model> and <metabase://metric/456|Metric>"
             (links/invert-slack-links text registry))))))

(deftest ^:parallel invert-slack-links-without-link-text-test
  (testing "inverts Slack links that have no display text"
    (let [registry {"https://metabase.example.com/dashboard/1" "metabase://dashboard/1"}
          text     "<https://metabase.example.com/dashboard/1>"]
      (is (= "<metabase://dashboard/1>"
             (links/invert-slack-links text registry))))))

(deftest ^:parallel invert-slack-links-unchanged-for-empty-registry-test
  (testing "returns text unchanged for empty registry"
    (let [text "<https://metabase.example.com/model/123|Model>"]
      (is (= text (links/invert-slack-links text {})))
      (is (= text (links/invert-slack-links text nil))))))

(deftest ^:parallel invert-slack-links-nil-input-test
  (testing "returns non-string input unchanged"
    (is (nil? (links/invert-slack-links nil {"https://a.com/b" "metabase://b"})))))

(deftest ^:parallel invert-slack-links-no-matching-entries-test
  (testing "handles registry entries that don't match text"
    (let [text "no links here"]
      (is (= text
             (links/invert-slack-links text {"https://a.com/model/1" "metabase://model/1"}))))))

;;; Slack round-trip tests

(deftest round-trip-slack-entity-links-test
  (testing "round-trip: resolve then invert returns original text for Slack entity links"
    (mt/with-temporary-setting-values [site-url "https://metabase.example.com"]
      (let [original "<metabase://model/123|My Model> and <metabase://dashboard/456|Dash>"
            registry (atom {})
            resolved (links/resolve-slack-links original {} {} registry)
            inverted (links/invert-slack-links resolved @registry)]
        (is (= original inverted))))))

(deftest round-trip-slack-query-links-test
  (testing "round-trip: resolve then invert for Slack query links"
    (mt/with-temporary-setting-values [site-url "https://metabase.example.com"]
      (let [query    (lib.tu/venues-query)
            original "<metabase://query/q1|Results>"
            registry (atom {})
            resolved (links/resolve-slack-links original {"q1" query} {} registry)
            inverted (links/invert-slack-links resolved @registry)]
        (is (= original inverted))))))

(deftest round-trip-slack-no-text-links-test
  (testing "round-trip: resolve then invert for Slack links without display text"
    (mt/with-temporary-setting-values [site-url "https://metabase.example.com"]
      (let [original "<metabase://dashboard/789>"
            registry (atom {})
            resolved (links/resolve-slack-links original {} {} registry)
            inverted (links/invert-slack-links resolved @registry)]
        (is (= original inverted))))))
