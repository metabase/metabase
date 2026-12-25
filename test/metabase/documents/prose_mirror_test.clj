(ns metabase.documents.prose-mirror-test
  (:require
   [clojure.test :refer :all]
   [metabase.documents.prose-mirror :as prose-mirror]))

(deftest ^:parallel update-ast-basic-test
  (testing "updates nodes that match predicate"
    (let [doc {:document {:type "doc"
                          :content [{:type "paragraph"
                                     :content [{:type "text"
                                                :text "Hello"}]}
                                    {:type "paragraph"
                                     :content [{:type "text"
                                                :text "World"}]}]}
               :content_type prose-mirror/prose-mirror-content-type}
          predicate #(and (map? %) (= (:type %) "text"))
          updater #(assoc % :text (str (:text %) "!"))
          result (prose-mirror/update-ast doc predicate updater)]
      (is (= "Hello!" (get-in result [:document :content 0 :content 0 :text])))
      (is (= "World!" (get-in result [:document :content 1 :content 0 :text]))))))

(deftest ^:parallel update-ast-non-matching-test
  (testing "leaves non-matching nodes unchanged"
    (let [doc {:document {:type "doc"
                          :content [{:type "paragraph"
                                     :content [{:type "text"
                                                :text "Hello"}]}
                                    {:type "heading"
                                     :content [{:type "text"
                                                :text "Title"}]}]}
               :content_type prose-mirror/prose-mirror-content-type}
          predicate #(and (map? %) (= (:type %) "paragraph"))
          updater #(assoc % :modified true)
          result (prose-mirror/update-ast doc predicate updater)]
      (is (true? (get-in result [:document :content 0 :modified])))
      (is (nil? (get-in result [:document :content 1 :modified]))))))

(deftest ^:parallel update-ast-empty-document-test
  (testing "handles empty document"
    (let [doc {:document {}
               :content_type prose-mirror/prose-mirror-content-type}
          predicate #(= (:type %) "text")
          updater #(assoc % :updated true)
          result (prose-mirror/update-ast doc predicate updater)]
      (is (= {} (:document result))))))

(deftest ^:parallel update-ast-nested-structures-test
  (testing "handles nested structures"
    (let [doc {:document {:type "doc"
                          :content [{:type "table"
                                     :content [{:type "table_row"
                                                :content [{:type "table_cell"
                                                           :content [{:type "paragraph"
                                                                      :content [{:type "text"
                                                                                 :text "Cell"}]}]}]}]}]}
               :content_type prose-mirror/prose-mirror-content-type}
          predicate #(and (map? %) (= (:type %) "text"))
          updater #(update % :text str "-updated")
          result (prose-mirror/update-ast doc predicate updater)]
      (is (= "Cell-updated"
             (get-in result [:document :content 0 :content 0 :content 0 :content 0 :content 0 :text]))))))

(deftest ^:parallel update-ast-all-node-types-test
  (testing "predicate receives all node types including non-maps"
    (let [doc {:document {:type "doc"
                          :content ["string-node"
                                    42
                                    {:type "paragraph"}]}
               :content_type prose-mirror/prose-mirror-content-type}
          visited-nodes (atom [])
          predicate (fn [node]
                      (swap! visited-nodes conj node)
                      false)
          updater identity]
      (prose-mirror/update-ast doc predicate updater)
      (is (some string? @visited-nodes))
      (is (some number? @visited-nodes))
      (is (some map? @visited-nodes)))))

(deftest ^:parallel update-ast-updater-function-test
  (testing "updater function is applied correctly"
    (let [doc {:document {:type "doc"
                          :attrs {:level 1}}
               :content_type prose-mirror/prose-mirror-content-type}
          predicate #(and (map? %) (contains? % :attrs))
          updater #(update-in % [:attrs :level] inc)
          result (prose-mirror/update-ast doc predicate updater)]
      (is (= 2 (get-in result [:document :attrs :level]))))))

(deftest ^:parallel update-ast-invalid-content-type-test
  (testing "throws exception for invalid content-type"
    (let [doc {:document {:type "doc"}
               :content_type "text/plain"}
          predicate identity
          updater identity]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Document does not have the prose mirror content-type"
           (prose-mirror/update-ast doc predicate updater))))))

(deftest ^:parallel update-ast-exception-data-test
  (testing "exception contains correct data"
    (let [doc {:document {:type "doc"}
               :content_type "application/json"}
          predicate identity
          updater identity]
      (try
        (prose-mirror/update-ast doc predicate updater)
        (is false "Should have thrown exception")
        (catch clojure.lang.ExceptionInfo e
          (let [data (ex-data e)]
            (is (= "application/json" (:content-type data)))
            (is (= 400 (:status-code data)))))))))

(deftest ^:parallel update-ast-preserve-fields-test
  (testing "preserves other document fields"
    (let [doc {:document {:type "doc"}
               :content_type prose-mirror/prose-mirror-content-type
               :id 123
               :name "Test Doc"
               :other-field "value"}
          predicate (constantly false)
          updater identity
          result (prose-mirror/update-ast doc predicate updater)]
      (is (= 123 (:id result)))
      (is (= "Test Doc" (:name result)))
      (is (= "value" (:other-field result))))))

(deftest ^:parallel update-ast-nil-document-test
  (testing "handles nil document"
    (let [doc {:document nil
               :content_type prose-mirror/prose-mirror-content-type}
          predicate identity
          updater identity
          result (prose-mirror/update-ast doc predicate updater)]
      (is (nil? (:document result))))))

(deftest ^:parallel update-ast-multiple-updates-test
  (testing "multiple updates on same node"
    (let [doc {:document {:type "text" :text "hello"}
               :content_type prose-mirror/prose-mirror-content-type}
          predicate #(and (map? %) (= (:type %) "text"))
          updater #(-> %
                       (update :text str "!")
                       (assoc :modified true))
          result (prose-mirror/update-ast doc predicate updater)]
      (is (= "hello!" (get-in result [:document :text])))
      (is (true? (get-in result [:document :modified]))))))

(deftest ^:parallel update-ast-content-type-constant-test
  (testing "works with valid prose-mirror content-type constant"
    (let [doc {:document {:type "doc"}
               :content_type prose-mirror/prose-mirror-content-type}
          predicate (constantly false)
          updater identity]
      (is (some? (prose-mirror/update-ast doc predicate updater))))))

(deftest ^:parallel collect-ast-basic-test
  (testing "collects values from matching nodes"
    (let [doc {:document {:type "doc"
                          :content [{:type "paragraph"
                                     :content [{:type "text"
                                                :text "Hello"}]}
                                    {:type "paragraph"
                                     :content [{:type "text"
                                                :text "World"}]}]}
               :content_type prose-mirror/prose-mirror-content-type}
          collector #(when (and (map? %) (= (:type %) "text"))
                       (:text %))
          result (prose-mirror/collect-ast doc collector)]
      (is (= ["Hello" "World"] (vec result))))))

(deftest ^:parallel collect-ast-empty-results-test
  (testing "returns empty sequence when no matches"
    (let [doc {:document {:type "doc"
                          :content [{:type "paragraph"
                                     :content [{:type "text"
                                                :text "Hello"}]}]}
               :content_type prose-mirror/prose-mirror-content-type}
          collector #(when (= (:type %) "nonexistent") %)
          result (prose-mirror/collect-ast doc collector)]
      (is (empty? result)))))

(deftest ^:parallel collect-ast-nil-filtering-test
  (testing "removes nils from results"
    (let [doc {:document {:type "doc"
                          :content [{:type "paragraph"
                                     :content [{:type "text"
                                                :text "Hello"}]}
                                    {:type "heading"
                                     :content [{:type "text"
                                                :text "Title"}]}]}
               :content_type prose-mirror/prose-mirror-content-type}
          collector #(when (and (map? %) (= (:type %) "text") (= (:text %) "Hello"))
                       (:text %))
          result (prose-mirror/collect-ast doc collector)]
      (is (= ["Hello"] (vec result))))))

(deftest ^:parallel collect-ast-nested-structures-test
  (testing "works with nested structures"
    (let [doc {:document {:type "doc"
                          :content [{:type "table"
                                     :content [{:type "table_row"
                                                :content [{:type "table_cell"
                                                           :content [{:type "paragraph"
                                                                      :content [{:type "text"
                                                                                 :text "Cell1"}]}]}
                                                          {:type "table_cell"
                                                           :content [{:type "paragraph"
                                                                      :content [{:type "text"
                                                                                 :text "Cell2"}]}]}]}]}]}
               :content_type prose-mirror/prose-mirror-content-type}
          collector #(when (and (map? %) (= (:type %) "text"))
                       (:text %))
          result (prose-mirror/collect-ast doc collector)]
      (is (= ["Cell1" "Cell2"] (vec result))))))

(deftest ^:parallel collect-ast-traversal-order-test
  (testing "collector receives all nodes in tree traversal order"
    (let [doc {:document {:type "doc"
                          :content [{:type "paragraph"
                                     :content [{:type "text"
                                                :text "First"}]}
                                    {:type "paragraph"
                                     :content [{:type "text"
                                                :text "Second"}]}]}
               :content_type prose-mirror/prose-mirror-content-type}
          visited-types (atom [])
          collector (fn [node]
                      (when (map? node)
                        (swap! visited-types conj (:type node)))
                      nil)]
      (doall (prose-mirror/collect-ast doc collector))
      (is (= ["doc" "paragraph" "text" "paragraph" "text"] @visited-types)))))

(deftest ^:parallel collect-ast-lazy-sequence-test
  (testing "returns lazy sequence"
    (let [doc {:document {:type "doc"
                          :content [{:type "text" :text "test"}]}
               :content_type prose-mirror/prose-mirror-content-type}
          collector #(when (map? %) (:type %))
          result (prose-mirror/collect-ast doc collector)]
      (is (instance? clojure.lang.LazySeq result)))))

(deftest ^:parallel collect-ast-empty-document-test
  (testing "handles empty document"
    (let [doc {:document {}
               :content_type prose-mirror/prose-mirror-content-type}
          collector #(when (map? %) (:type %))
          result (prose-mirror/collect-ast doc collector)]
      (is (empty? result)))))

(deftest ^:parallel collect-ast-nil-document-test
  (testing "handles nil document"
    (let [doc {:document nil
               :content_type prose-mirror/prose-mirror-content-type}
          collector identity
          result (prose-mirror/collect-ast doc collector)]
      (is (empty? result)))))

(deftest ^:parallel collect-ast-complex-objects-test
  (testing "collector can return complex objects"
    (let [doc {:document {:type "doc"
                          :content [{:type "paragraph"
                                     :attrs {:id "p1"}
                                     :content [{:type "text"
                                                :text "Hello"}]}]}
               :content_type prose-mirror/prose-mirror-content-type}
          collector #(when (and (map? %) (= (:type %) "paragraph"))
                       {:id (get-in % [:attrs :id])
                        :type (:type %)})
          result (prose-mirror/collect-ast doc collector)]
      (is (= [{:id "p1" :type "paragraph"}] (vec result))))))

(deftest ^:parallel collect-ast-invalid-content-type-test
  (testing "throws exception for invalid content-type"
    (let [doc {:document {:type "doc"}
               :content_type "text/plain"}
          collector identity]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Document does not have the prose mirror content-type"
           (prose-mirror/collect-ast doc collector))))))

(deftest ^:parallel collect-ast-exception-data-test
  (testing "exception contains correct data for collect-ast"
    (let [doc {:document {:type "doc"}
               :content_type "application/xml"}
          collector identity]
      (try
        (doall (prose-mirror/collect-ast doc collector))
        (is false "Should have thrown exception")
        (catch clojure.lang.ExceptionInfo e
          (let [data (ex-data e)]
            (is (= "application/xml" (:content-type data)))
            (is (= 400 (:status-code data)))))))))

(deftest ^:parallel collect-ast-card-embed-test
  (testing "works with card embed nodes"
    (let [doc {:document {:type "doc"
                          :content [{:type prose-mirror/card-embed-type
                                     :attrs {:cardId 123}}]}
               :content_type prose-mirror/prose-mirror-content-type}
          collector #(when (and (map? %) (= (:type %) prose-mirror/card-embed-type))
                       (get-in % [:attrs :cardId]))
          result (prose-mirror/collect-ast doc collector)]
      (is (= [123] (vec result))))))

(deftest ^:parallel collect-ast-order-preservation-test
  (testing "preserves order of collection"
    (let [doc {:document {:type "doc"
                          :content [{:type "text" :text "first"}
                                    {:type "text" :text "second"}
                                    {:type "text" :text "third"}]}
               :content_type prose-mirror/prose-mirror-content-type}
          collector #(when (and (map? %) (= (:type %) "text"))
                       (:text %))
          result (prose-mirror/collect-ast doc collector)]
      (is (= ["first" "second" "third"] (vec result))))))

(deftest ^:parallel ast->text-test
  (testing "joins text from all text nodes across nested blocks, in document order"
    (let [ast {:type "doc"
               :content [{:type "heading" :content [{:type "text" :text "Title"}]}
                         {:type "paragraph" :content [{:type "text" :text "Hello"}
                                                      {:type "text" :text "world"}]}]}]
      (is (= "Title Hello world" (prose-mirror/ast->text ast)))))
  (testing "includes the visible label of reference nodes (smart links, mentions), in document order"
    (let [ast {:type "doc"
               :content [{:type "paragraph"
                          :content [{:type "text" :text "see"}
                                    {:type prose-mirror/smart-link-type
                                     :attrs {:model "card" :entityId "abc" :label "Orders Question"}}
                                    {:type "text" :text "and"}
                                    {:type "mention" :attrs {:id 7 :label "Jane Doe"}}]}]}]
      (is (= "see Orders Question and Jane Doe" (prose-mirror/ast->text ast)))))
  (testing "ignores nodes that render no inline prose (card embeds, label-less references, layout containers)"
    (let [ast {:type "doc"
               :content [{:type "paragraph" :content [{:type "text" :text "before"}]}
                         {:type prose-mirror/card-embed-type :attrs {:id 42}}
                         {:type prose-mirror/smart-link-type :attrs {:model "card" :entityId "abc"}}
                         {:type "paragraph" :content [{:type "text" :text "after"}]}]}]
      (is (= "before after" (prose-mirror/ast->text ast)))))
  (testing "includes the text inside callouts and collapsible sections"
    (let [ast {:type "doc"
               :content [{:type "tableOfContents" :attrs {:_id "toc"}}
                         {:type "callout" :attrs {:variant "warning"}
                          :content [{:type "paragraph" :content [{:type "text" :text "careful"}]}]}
                         {:type "collapsibleSection" :attrs {:_id "cs"}
                          :content [{:type "collapsibleSummary" :content [{:type "text" :text "summary"}]}
                                    {:type "paragraph" :content [{:type "text" :text "hidden"}]}]}]}]
      (is (= "careful summary hidden" (prose-mirror/ast->text ast)))))
  (testing "returns an empty string for an empty document"
    (is (= "" (prose-mirror/ast->text {:type "doc" :content []})))
    (is (= "" (prose-mirror/ast->text nil)))))

(deftest ^:parallel insert-card-embed-test
  (let [doc {:document {:type "doc"
                        :content [{:type "paragraph" :content [{:type "text" :text "one"}]}
                                  {:type "paragraph" :content [{:type "text" :text "two"}]}]}
             :content_type prose-mirror/prose-mirror-content-type}
        embed-attrs (fn [node] (-> node :content first :attrs))]
    (testing "a nil index appends the embed at the end"
      (let [result (prose-mirror/insert-card-embed doc 42 nil)]
        (is (= 3 (count (get-in result [:document :content]))))
        (is (= "resizeNode" (get-in result [:document :content 2 :type])))
        (is (= 42 (get (embed-attrs (get-in result [:document :content 2])) :id)))
        (is (uuid? (get (embed-attrs (get-in result [:document :content 2])) :_id)))))
    (testing "an index inserts before the block currently at that index"
      (let [result (prose-mirror/insert-card-embed doc 42 1)]
        (is (= 42 (get (embed-attrs (get-in result [:document :content 1])) :id)))
        (is (= "two" (get-in result [:document :content 2 :content 0 :text])))))
    (testing "index 0 inserts at the very top"
      (is (= 42 (-> (prose-mirror/insert-card-embed doc 42 0)
                    (get-in [:document :content 0])
                    embed-attrs
                    (get :id)))))
    (testing "out-of-range indexes are clamped"
      (is (= 42 (-> (prose-mirror/insert-card-embed doc 42 99)
                    (get-in [:document :content 2])
                    embed-attrs
                    (get :id))))
      (is (= 42 (-> (prose-mirror/insert-card-embed doc 42 -5)
                    (get-in [:document :content 0])
                    embed-attrs
                    (get :id)))))
    (testing "extra-attrs are merged onto the cardEmbed"
      (let [result (prose-mirror/insert-card-embed doc 42 nil {:stored_result_id 9
                                                               :chart_href "/x"
                                                               :child_target_id "3"
                                                               :host_data {:query_ids [101 102]}})
            attrs  (embed-attrs (get-in result [:document :content 2]))]
        (is (= 42 (get attrs :id)))
        (is (= 9 (get attrs :stored_result_id)))
        (is (= "/x" (get attrs :chart_href)))
        (is (= "3" (get attrs :child_target_id)))
        (is (= {:query_ids [101 102]} (get attrs :host_data)))
        (is (uuid? (get attrs :_id)))))))

(deftest ^:parallel insert-card-embed-empty-document-test
  (testing "inserting into an empty or nil ast produces a doc with just the embed"
    (doseq [document [{:type "doc" :content []} nil]]
      (let [result (prose-mirror/insert-card-embed
                    {:document document
                     :content_type prose-mirror/prose-mirror-content-type}
                    7 nil)
            attrs  (-> result :document :content first :content first :attrs)]
        (is (= "doc" (get-in result [:document :type])))
        (is (= 1 (count (get-in result [:document :content]))))
        (is (= "resizeNode" (get-in result [:document :content 0 :type])))
        (is (= 7 (get attrs :id)))
        (is (uuid? (get attrs :_id)))))))

(deftest ^:parallel insert-card-embed-invalid-content-type-test
  (testing "throws for non-prose-mirror documents"
    (is (thrown-with-msg?
         Exception #"Document does not have the prose mirror content-type"
         (prose-mirror/insert-card-embed {:document {:type "doc" :content []}
                                          :content_type "text/plain"}
                                         7 nil)))))

(deftest ^:parallel node-entity-id-test
  (testing "returns the id for a well-formed positive-integer reference"
    (is (= 7 (prose-mirror/node-entity-id {:type prose-mirror/smart-link-type :attrs {:entityId 7}})))
    (is (= 7 (prose-mirror/node-entity-id {:type prose-mirror/card-embed-type :attrs {:id 7}}))))
  (testing "returns nil for any id that is not a positive integer"
    (doseq [id [{:a 1} {:b [1]} [{:c "x"}] "7" 0 -1 nil]]
      (is (nil? (prose-mirror/node-entity-id {:type prose-mirror/smart-link-type :attrs {:entityId id}}))
          (str "smartLink entityId=" (pr-str id)))
      (is (nil? (prose-mirror/node-entity-id {:type prose-mirror/card-embed-type :attrs {:id id}}))
          (str "cardEmbed id=" (pr-str id))))))
