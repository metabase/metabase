(ns metabase.queries.sandbox-question-copy-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.collections.core :as collections]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metrics.test-util :as metrics.tu]
   [metabase.queries.core :as queries]
   [metabase.queries.models.card.metadata :as card.metadata]
   [metabase.queries.sandbox-questions :as sandbox-questions]
   [metabase.queries.test-util :as queries.tu]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(defn- stored-query [card-id]
  (lib/query (mt/metadata-provider) (t2/select-one-fn :dataset_query :model/Card :id card-id)))

(defn- card-rows [card-id]
  (mt/rows (qp/process-query (stored-query card-id))))

(defn- references [card-id]
  (lib/all-referenced-entity-ids [(stored-query card-id)]))

(defn- check-copies
  [{:keys [copies copy-ids] :as copy-result} original-id]
  (let [copy-id  (get copy-ids original-id)
        copy-set (set (vals copy-ids))]
    (is (some? copy-id))
    (is (= (count copies) (count copy-ids)))
    (doseq [{:keys [id] :as copy} copies]
      (testing (str "copy " id)
        (is (queries/sandbox-question? copy))
        (is (nil? (:sandbox_id copy)))
        (is (= (get copy-ids (:source_question_id copy)) id))
        (let [{:keys [card snippet segment measure]} (references id)]
          (is (every? copy-set card) "every card reference leads to a copy")
          (is (empty? snippet))
          (is (empty? segment))
          (is (empty? measure)))))
    (is (= (card-rows original-id) (card-rows copy-id)))
    copy-result))

(defmacro ^:private with-cards-cleanup [& body]
  `(mt/with-model-cleanup [:model/Card]
     ~@body))

(deftest copy-plain-question-test
  (with-cards-cleanup
    (let [original (queries.tu/card! (-> (queries.tu/table-query :venues) (lib/limit 5)))
          {:keys [copies copy-ids] :as result} (check-copies (queries.tu/copy-question! original) original)
          copy     (first copies)]
      (testing "the copy keeps the original's name, type and result metadata, and records its original"
        (is (= {original (:id copy)} copy-ids))
        (is (= (t2/select-one [:model/Card :name :type :result_metadata] :id original)
               (t2/select-one [:model/Card :name :type :result_metadata] :id (:id copy))))
        (is (= original (:source_question_id copy)))
        (is (= (collections/sandbox-questions-collection-id) (:collection_id copy))))
      result)))

(defn- snippet! [content & [snippet-name]]
  (t2/insert-returning-pk! :model/NativeQuerySnippet {:name       (or snippet-name (mt/random-name))
                                                      :content    content
                                                      :creator_id (mt/user->id :crowberto)}))

(defmacro ^:private with-snippets-cleanup [& body]
  `(mt/with-model-cleanup [:model/Card :model/NativeQuerySnippet]
     ~@body))

(deftest copy-source-card-test
  (with-cards-cleanup
    (testing "MBQL on MBQL"
      (let [source   (queries.tu/card! (-> (queries.tu/table-query :venues) (lib/limit 10)))
            original (queries.tu/card! (-> (queries.tu/card-query source) (lib/limit 3)))]
        (is (= 2 (count (:copies (check-copies (queries.tu/copy-question! original) original)))))))
    (testing "MBQL on native"
      (let [source   (queries.tu/card! (queries.tu/native-query "SELECT ID, NAME FROM VENUES ORDER BY ID LIMIT 10"))
            original (queries.tu/card! (-> (queries.tu/card-query source) (lib/limit 3)))]
        (is (= 2 (count (:copies (check-copies (queries.tu/copy-question! original) original)))))))))

(deftest copy-join-test
  (with-cards-cleanup
    (let [mp         (mt/metadata-provider)
          categories (queries.tu/card! (queries.tu/table-query :categories))
          base       (queries.tu/table-query :venues)
          join-card  (lib.metadata/card mp categories)
          original   (queries.tu/card! (-> base
                                           (lib/join (lib/join-clause join-card
                                                                      [(lib/= (lib.metadata/field mp (mt/id :venues :category_id))
                                                                              (-> (lib/returned-columns (lib/query mp join-card))
                                                                                  (->> (filter #(= "ID" (:name %))))
                                                                                  first))]))
                                           (lib/order-by (lib.metadata/field mp (mt/id :venues :id)))
                                           (lib/limit 5)))]
      (is (= 2 (count (:copies (check-copies (queries.tu/copy-question! original) original))))))))

(deftest copy-card-tag-test
  (with-cards-cleanup
    (testing "a native question naming an MBQL question"
      (let [source   (queries.tu/card! (-> (queries.tu/table-query :venues) (lib/limit 10)))
            original (queries.tu/card! (queries.tu/native-query (format "SELECT ID FROM {{#%d-src}} AS src ORDER BY ID LIMIT 3" source)))]
        (is (= 2 (count (:copies (check-copies (queries.tu/copy-question! original) original)))))))
    (testing "a native question naming a native question, inside an optional clause too"
      (let [source   (queries.tu/card! (queries.tu/native-query "SELECT ID FROM VENUES WHERE ID < 5"))
            original (queries.tu/card! (queries.tu/native-query (format "SELECT count(*) FROM {{#%d}} AS src [[WHERE ID IN (SELECT ID FROM {{#%d}})]]"
                                                                        source source)))]
        (is (= 2 (count (:copies (check-copies (queries.tu/copy-question! original) original)))))))))

(deftest copy-metric-test
  (with-cards-cleanup
    (let [mp       (mt/metadata-provider)
          metric   (queries.tu/card! (-> (queries.tu/table-query :venues) (lib/aggregate (lib/count))) :type :metric)
          original (queries.tu/card! (-> (queries.tu/table-query :venues)
                                         (lib/aggregate (lib.metadata/metric mp metric))
                                         (lib/breakout (lib.metadata/field mp (mt/id :venues :price)))))
          {:keys [copies copy-ids]} (check-copies (queries.tu/copy-question! original) original)]
      (is (= 2 (count copies)))
      (testing "a metric stays a metric, and the reference stays a metric reference"
        (is (= :metric (t2/select-one-fn :type :model/Card :id (copy-ids metric))))
        (is (= #{(copy-ids metric)} (lib/all-metric-ids (stored-query (copy-ids original)))))))))

(deftest copy-metric-keeps-curated-dimensions-test
  (with-cards-cleanup
    (let [metric             (queries.tu/card! (-> (queries.tu/table-query :venues) (lib/aggregate (lib/count)))
                                               :type :metric)
          _                  (metrics.tu/store-default-dimensions! metric)
          {:keys [copy-ids]} (check-copies (queries.tu/copy-question! metric) metric)]
      (is (seq (metrics.tu/curated-dimensions metric)))
      (is (= (metrics.tu/curated-dimensions metric)
             (metrics.tu/curated-dimensions (copy-ids metric)))))))

(deftest copy-model-test
  (with-cards-cleanup
    (let [model    (queries.tu/card! (-> (queries.tu/table-query :venues) (lib/limit 10)) :type :model)
          original (queries.tu/card! (-> (queries.tu/card-query model) (lib/limit 3)))
          {:keys [copy-ids]} (check-copies (queries.tu/copy-question! original) original)]
      (is (= :model (t2/select-one-fn :type :model/Card :id (copy-ids model))))
      (is (= (t2/select-one-fn :result_metadata :model/Card :id model)
             (t2/select-one-fn :result_metadata :model/Card :id (copy-ids model)))))))

(deftest copy-segment-test
  (mt/with-temp [:model/Segment {segment :id} {:table_id   (mt/id :venues)
                                               :definition (let [mp (mt/metadata-provider)]
                                                             (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                                 (lib/filter (lib/= (lib.metadata/field mp (mt/id :venues :price)) 2))))}]
    (with-cards-cleanup
      (let [mp       (mt/metadata-provider)
            original (queries.tu/card! (-> (queries.tu/table-query :venues)
                                           (lib/filter (lib.metadata/segment mp segment))
                                           (lib/aggregate (lib/count))))]
        (check-copies (queries.tu/copy-question! original) original)))))

(deftest copy-measure-test
  (mt/with-temp [:model/Measure {measure :id} {:name       "Venue count"
                                               :table_id   (mt/id :venues)
                                               :definition (let [mp (mt/metadata-provider)]
                                                             (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                                 (lib/aggregate (lib/count))))}]
    (with-cards-cleanup
      (let [mp       (mt/metadata-provider)
            original (queries.tu/card! (-> (queries.tu/table-query :venues)
                                           (lib/aggregate (lib.metadata/measure mp measure))
                                           (lib/breakout (lib.metadata/field mp (mt/id :venues :price)))))]
        (check-copies (queries.tu/copy-question! original) original)))))

(deftest copy-snippet-test
  (with-snippets-cleanup
    (testing "a snippet, one in a snippet, and one in an optional clause"
      (let [inner    (snippet! "PRICE = 2" "inner")
            outer    (snippet! "ID < 50 AND {{snippet: inner}}" "outer")
            names    {"inner" inner, "outer" outer}
            original (queries.tu/card! (queries.tu/native-query "SELECT count(*) FROM VENUES WHERE {{snippet: outer}} [[AND {{snippet: inner}}]]"
                                                                names))]
        (check-copies (queries.tu/copy-question! original) original)))
    (testing "an inlined comment that hides nothing"
      (let [snippet  (snippet! "PRICE = 2 -- the cheap ones\n" "cheap")
            original (queries.tu/card! (queries.tu/native-query "SELECT count(*) FROM VENUES WHERE {{snippet: cheap}} AND ID < 50"
                                                                {"cheap" snippet}))]
        (check-copies (queries.tu/copy-question! original) original)))))

(defn- card-count []
  (t2/count :model/Card))

(defn- refusal-reason!
  "The `:reason` of the refusal to copy `card-id`, after checking that the refusal leaves no copy behind."
  [card-id]
  (let [before (card-count)]
    (try
      (queries.tu/copy-question! card-id)
      :copied
      (catch clojure.lang.ExceptionInfo e
        (is (= before (card-count)) "no copies are left behind")
        (is (= 400 (:status-code (ex-data e))))
        (is (string? (ex-message e)))
        (:reason (ex-data e))))))

(deftest refused-snippet-test
  (with-snippets-cleanup
    (let [original (fn [sql content]
                     (let [snippet-name (u/lower-case-en (mt/random-name))
                           snippet      (snippet! content snippet-name)]
                       (queries.tu/card! (queries.tu/native-query (str/replace sql "{{snippet: s}}" (str "{{snippet: " snippet-name "}}"))
                                                                  {snippet-name snippet}))))]
      (testing "a line comment hides a tag on the same line"
        (is (= :snippet-changes-template
               (refusal-reason! (original "SELECT count(*) FROM VENUES WHERE {{snippet: s}} [[AND ID < {{max}}]]"
                                          "PRICE = 2 -- note")))))
      (testing "an unclosed block comment hides a tag"
        (is (= :snippet-changes-template
               (refusal-reason! (original "SELECT count(*) FROM VENUES WHERE {{snippet: s}} [[AND ID < {{max}}]] */"
                                          "PRICE = 2 /* note")))))
      (testing "]] in a snippet inside an optional clause"
        (is (= :snippet-changes-template
               (refusal-reason! (original "SELECT count(*) FROM VENUES WHERE ID > 0 [[AND {{snippet: s}} AND ID < {{max}}]]"
                                          "NAME <> ']]'")))))
      (testing "tag-like text in a comment, inside an optional clause"
        (is (= :snippet-changes-template
               (refusal-reason! (original "SELECT count(*) FROM VENUES WHERE ID > 0 [[AND {{snippet: s}} AND ID < {{max}}]]"
                                          "PRICE = 2 /* {{other}} */")))))
      (testing "a snippet tag inside an optional clause points at a missing snippet"
        (let [snippet (snippet! "PRICE = 2")
              card-id (queries.tu/card! (queries.tu/native-query "SELECT count(*) FROM VENUES WHERE ID > 0 [[AND {{snippet: gone}} AND ID < {{max}}]]"
                                                                 {"gone" snippet}))]
          (t2/delete! :model/NativeQuerySnippet :id snippet)
          (is (= :missing-snippet (refusal-reason! card-id)))))
      (testing "a snippet names a card the query does not define"
        (let [source (queries.tu/card! (-> (queries.tu/table-query :venues) (lib/limit 10)))]
          (is (= :undefined-card-tag
                 (refusal-reason! (original "SELECT count(*) FROM {{snippet: s}}"
                                            (format "(SELECT ID FROM {{#%d}}) AS src" source))))))))))

(defn- snippet-chain-query!
  "A native query on the top of a chain of snippets `depth` deep, each snippet using the one below it twice, so that
  the query expands 2^`depth` snippets."
  [depth]
  (let [prefix (u/lower-case-en (mt/random-name))
        names  (mapv #(str prefix %) (range (inc depth)))
        ids    (reduce (fn [ids k]
                         (conj ids (snippet! (if (zero? k)
                                               "ID > 0"
                                               (format "{{snippet: %s}} AND {{snippet: %s}}" (names (dec k)) (names (dec k))))
                                             (names k))))
                       []
                       (range (inc depth)))]
    ;; the native editor stores a tag for each snippet the query uses at any depth
    (assoc-in (lib/native-query (mt/metadata-provider) (format "SELECT count(*) FROM VENUES WHERE {{snippet: %s}}" (peek names)))
              [:stages 0 :template-tags]
              (mapv (fn [snippet-name id]
                      {:type         :snippet
                       :name         (str "snippet: " snippet-name)
                       :snippet-name snippet-name
                       :snippet-id   id
                       :display-name snippet-name
                       :id           (str (random-uuid))})
                    names ids))))

(deftest copy-refuses-snippets-the-query-processor-refuses-test
  (with-snippets-cleanup
    (testing "control: a chain of snippets the query processor runs is copied"
      (let [original (queries.tu/card! (snippet-chain-query! 4))]
        (check-copies (queries.tu/copy-question! original) original)))
    (testing "a chain of 16,384 snippet expansions"
      (let [original (queries.tu/card! (snippet-chain-query! 14))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"too many snippets"
                              (qp/process-query (stored-query original)))
            "the query processor refuses to run it")
        (is (= :snippet-limit (refusal-reason! original)) "the copy refuses it too")))
    (testing "SQL longer than the query processor runs"
      (let [original (queries.tu/card! (snippet-chain-query! 4))]
        (with-redefs [lib/max-substituted-sql-length 100]
          (is (= :snippet-limit (refusal-reason! original))))))))

(deftest nested-references-test
  (with-cards-cleanup
    (let [bottom   (queries.tu/card! (-> (queries.tu/table-query :venues) (lib/limit 20)))
          middle   (queries.tu/card! (-> (queries.tu/card-query bottom) (lib/limit 10)) :type :model)
          tagged   (queries.tu/card! (queries.tu/native-query "SELECT ID FROM VENUES WHERE ID < 4"))
          top      (queries.tu/card! (queries.tu/native-query (format "SELECT count(*) FROM {{#%d}} AS m WHERE ID IN (SELECT ID FROM {{#%d}})"
                                                                      middle tagged)))
          {:keys [copies copy-ids]} (check-copies (queries.tu/copy-question! top) top)]
      (is (= #{bottom middle tagged top} (set (keys copy-ids))))
      (is (= (copy-ids top) (:id (first copies))) "the copy of the question comes first")
      (testing "a question reached twice is copied once"
        (let [shared (queries.tu/card! (-> (queries.tu/card-query bottom) (lib/limit 5)))
              joined (queries.tu/card! (queries.tu/native-query (format "SELECT count(*) FROM {{#%d}} AS a, {{#%d}} AS b" shared bottom)))]
          (is (= 3 (count (:copies (check-copies (queries.tu/copy-question! joined) joined))))))))))

(deftest cycle-test
  (with-cards-cleanup
    (let [a (queries.tu/card! (queries.tu/native-query "SELECT 1 AS ID"))
          b (queries.tu/card! (queries.tu/native-query (format "SELECT ID FROM {{#%d}} AS a" a)))]
      (t2/update! :model/Card :id a {:dataset_query (queries.tu/native-query (format "SELECT ID FROM {{#%d}} AS b" b))})
      (is (= :circular-reference (refusal-reason! a))))))

(deftest broken-reference-test
  (with-cards-cleanup
    (let [source   (queries.tu/card! (-> (queries.tu/table-query :venues) (lib/limit 10)))
          original (queries.tu/card! (-> (queries.tu/card-query source) (lib/limit 3)))]
      (t2/delete! :model/Card :id source)
      (is (= :missing-question (refusal-reason! original)))
      (t2/delete! :model/Card :id original)
      (testing "the question itself is gone"
        (is (= :missing-question (refusal-reason! original)))))))

(deftest copy-questions-statement-count-test
  (mt/with-model-cleanup [:model/Card]
    (let [originals (vec (repeatedly 6 #(let [lower (queries.tu/card! (-> (queries.tu/table-query :venues) (lib/limit 3)))]
                                          (queries.tu/card! (queries.tu/card-query lower)))))
          counted   (fn [ids] (events.tu/statement-count! #(queries/copy-questions! ids nil)))]
      (counted (subvec originals 0 1))
      (is (= (counted (subvec originals 0 2)) (counted originals))))))

(defn- newest-card-id []
  (t2/select-one-pk :model/Card {:order-by [[:id :desc]]}))

(deftest copy-reuses-the-snapshots-of-the-draft-test
  (with-cards-cleanup
    (let [y      (queries.tu/card! (queries.tu/price-venues-query 1))
          x      (queries.tu/card! (queries.tu/card-query y))
          z      (queries.tu/card! (queries.tu/card-query y))
          {copy-ids :copy-ids} (queries.tu/copy-question! x)
          x-copy (copy-ids x)
          y-copy (copy-ids y)]
      (t2/update! :model/Card :id y {:dataset_query (queries.tu/price-venues-query 2)})
      (testing "a new question that reads an original the draft has a snapshot of is copied to read that snapshot,
                which stays as it is although its original has changed"
        (let [{:keys [copies copy-ids]} (queries/copy-questions! [z] {:snapshot-ids [x-copy]})
              z-copy                    (copy-ids z)]
          (is (= [z] (map :source_question_id copies)))
          (is (= y-copy (copy-ids y)))
          (is (= #{y-copy} (lib/all-source-card-ids (stored-query z-copy))))
          (is (= (card-rows y-copy) (card-rows z-copy)))))
      (testing "an original the draft has a snapshot of is not copied again"
        (let [before (newest-card-id)
              {:keys [copies copy-ids]} (queries/copy-questions! [y] {:snapshot-ids [x-copy]})]
          (is (= [] copies))
          (is (= y-copy (copy-ids y)))
          (is (= before (newest-card-id)))))
      (testing "a re-read copies the original again, with what its snapshot reads, and replaces those snapshots"
        (let [{:keys [copies replacements query]} (queries/reread-originals! (queries.tu/card-query x-copy) [x] nil)
              copy-ids                            (into {} (map (juxt :source_question_id :id)) copies)]
          (is (= {x-copy (copy-ids x), y-copy (copy-ids y)} replacements))
          (is (= #{(copy-ids x)} (lib/all-source-card-ids query)))
          (is (= (card-rows y) (card-rows (copy-ids y)))))))))

(deftest unreferenced-snippet-tag-is-removed-test
  (with-snippets-cleanup
    (let [snippet-id   (snippet! "PRICE = 2" "unused_snip")
          snippet-tags (fn [query]
                         (filter #(= :snippet (:type %)) (lib/all-template-tags query)))]
      (testing "control: a referenced snippet tag is inlined and removed"
        (let [q        (queries.tu/native-query "SELECT count(*) FROM VENUES WHERE {{snippet: unused_snip}}"
                                                {"unused_snip" snippet-id})
              inlined  (sandbox-questions/inline-snippets-segments-and-measures q)
              original (queries.tu/card! q)
              {:keys [copy-ids]} (check-copies (queries.tu/copy-question! original) original)]
          (is (empty? (snippet-tags inlined)))
          (is (empty? (snippet-tags (stored-query (copy-ids original)))))))
      (let [q (assoc-in (lib/native-query (mt/metadata-provider) "SELECT 1")
                        [:stages 0 :template-tags]
                        [{:type         :snippet
                          :name         "snippet: unused_snip"
                          :snippet-name "unused_snip"
                          :snippet-id   snippet-id
                          :display-name "unused_snip"
                          :id           (str (random-uuid))}])]
        (testing "inline-snippets-segments-and-measures removes an unreferenced snippet tag"
          (is (empty? (snippet-tags (sandbox-questions/inline-snippets-segments-and-measures q)))))
        (testing "copy-questions! removes an unreferenced snippet tag"
          (let [original           (queries.tu/card! q)
                _                  (is (seq (snippet-tags (stored-query original)))
                                       "premise: the original stores the unreferenced snippet tag")
                {:keys [copy-ids]} (queries.tu/copy-question! original)
                copy-id            (copy-ids original)]
            (is (some? copy-id))
            (is (empty? (snippet-tags (stored-query copy-id))))))))))

(deftest non-canonical-snippet-tag-spacing-is-inlined-test
  (with-snippets-cleanup
    (let [snippet-id    (snippet! "PRICE = 2" "my_snip")
          query-for     (fn [sql tag-name]
                          (assoc-in (lib/native-query (mt/metadata-provider) sql)
                                    [:stages 0 :template-tags]
                                    [{:type         :snippet
                                      :name         tag-name
                                      :snippet-name "my_snip"
                                      :snippet-id   snippet-id
                                      :display-name "my_snip"
                                      :id           (str (random-uuid))}]))
          expected-sql  "SELECT count(*) FROM VENUES WHERE PRICE = 2"
          canonical     (query-for "SELECT count(*) FROM VENUES WHERE {{snippet: my_snip}}" "snippet: my_snip")
          expected-rows (mt/rows (qp/process-query canonical))]
      (testing "control: canonical single-space snippet tag inlines and copies cleanly"
        (let [inlined  (sandbox-questions/inline-snippets-segments-and-measures canonical)
              original (queries.tu/card! canonical)]
          (is (= expected-sql (get-in inlined [:stages 0 :native])))
          (check-copies (queries.tu/copy-question! original) original)))
      (doseq [[label sql tag-name]
              [["no space after snippet:"
                "SELECT count(*) FROM VENUES WHERE {{snippet:my_snip}}"
                "snippet:my_snip"]
               ["extra spaces after snippet:"
                "SELECT count(*) FROM VENUES WHERE {{snippet:  my_snip}}"
                "snippet:  my_snip"]]]
        (testing label
          (let [q (query-for sql tag-name)]
            (is (= expected-rows (mt/rows (qp/process-query q)))
                "premise: the query processor executes the query cleanly")
            (testing "inline-snippets-segments-and-measures"
              (is (= {:native expected-sql, :snippet-tags ()}
                     (let [inlined (sandbox-questions/inline-snippets-segments-and-measures q)]
                       {:native       (get-in inlined [:stages 0 :native])
                        :snippet-tags (filter #(= :snippet (:type %)) (lib/all-template-tags inlined))}))))
            (testing "copy-questions!"
              (let [original (queries.tu/card! q)]
                (is (some? (check-copies (queries.tu/copy-question! original) original)))))))))))

(deftest copy-native-question-without-metadata-does-not-query-warehouse-test
  (with-cards-cleanup
    (let [with-meta     (queries.tu/card! (queries.tu/native-query "SELECT ID, NAME FROM VENUES ORDER BY ID LIMIT 3"))
          without-meta  (queries.tu/card! (queries.tu/native-query "SELECT ID, NAME FROM VENUES ORDER BY ID LIMIT 3"))
          _             (t2/update! :model/Card :id without-meta {:result_metadata nil})
          metadata-runs (fn [card-id]
                          (let [calls (atom 0)
                                orig  (mt/original-fn #'card.metadata/maybe-async-recomputed-metadata)]
                            (mt/with-dynamic-fn-redefs [card.metadata/maybe-async-recomputed-metadata
                                                        (fn [& args]
                                                          (swap! calls inc)
                                                          (apply orig args))]
                              (queries/copy-questions! [card-id] nil)
                              @calls)))]
      (is (some? (t2/select-one-fn :result_metadata :model/Card :id with-meta))
          "premise: control card has stored result_metadata")
      (is (nil? (t2/select-one-fn :result_metadata :model/Card :id without-meta))
          "premise: target card has nil result_metadata")
      (testing "control: copying a native card with stored result_metadata does not query the warehouse"
        (is (= 0 (metadata-runs with-meta))))
      (testing "copying a native card with nil result_metadata does not query the warehouse"
        (is (= 0 (metadata-runs without-meta)))))))

(deftest snapshot-states-reports-corrupt-source-question-error-test
  (with-cards-cleanup
    (let [original        (queries.tu/card! (queries.tu/price-venues-query 1))
          {[snapshot] :copies} (queries.tu/copy-question! original)]
      (testing "control: an unchanged original reports :current"
        (is (= {(:id snapshot) {:state :current}}
               (queries/snapshot-states [snapshot]))))
      (testing "an original whose dataset_query is corrupt reports :changed with :error instead of throwing"
        (t2/update! :model/Card :id original {:dataset_query {}})
        (is (=? {(:id snapshot) {:state :changed
                                 :error {:reason  keyword?
                                         :message string?}}}
                (queries/snapshot-states [snapshot])))))))
