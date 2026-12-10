(ns metabase-enterprise.search.semantic.options-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.search.semantic.db.datasource :as semantic.datasource]
   [metabase-enterprise.search.semantic.test-util :as semantic.tu]
   [metabase.search.config :as search.config]
   [metabase.search.impl :as search.impl]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.options-test :as options.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db :test-users))

(deftest semantic-indexed-filters-test
  (when (semantic.datasource/dedicated-url-configured?)
    (options.tu/do-with-filter-fixture!
     (fn [{:keys [cases boundary-cases base rows]}]
       (let [ids         (into #{} (map :model_id) rows)
             documents   (into [] (filter #(and (= "card" (:model %)) (ids (str (:id %)))))
                               (search.ingestion/searchable-documents))
             native-term (get-in cases [:native-query :options :search-string])
             vector-term "unmatchedvectorterm"
             ;; Each pass leaves the expected rows to one arm of the hybrid query: the keyword pass searches the
             ;; card name with an orthogonal query vector, the vector pass a term that no document contains.
             ;; Native-query matching is keyword-only, so the vector pass leaves that case out.
             passes      {:keyword {:search-string (:search-string base), :cases (concat cases boundary-cases)}
                          :vector  {:search-string vector-term
                                    :cases         (concat (dissoc cases :native-query) boundary-cases)}}
             embeddings  (assoc (zipmap (map :embeddable_text documents) (repeat [1.0 0.0 0.0 0.0]))
                                (:search-string base) [0.0 0.0 1.0 0.0]
                                vector-term [1.0 0.0 0.0 0.0]
                                native-term [0.0 1.0 0.0 0.0])]
         (is (= ids (into #{} (map (comp str :id)) documents)))
         (mt/with-premium-features #{:semantic-search :content-verification}
           (mt/with-test-user :crowberto
             (semantic.tu/with-mock-embeddings embeddings
               (semantic.tu/with-test-db! {:mode :mock-initialized, :cleanup :both}
                 (semantic.tu/upsert-index! documents :serial? true)
                 (doseq [[pass {:keys [search-string], pass-cases :cases}] passes
                         strategy search.config/vector-search-strategies
                         [filter-key {:keys [expected], :as filter-case}] pass-cases]
                   (testing (str pass " " strategy " " filter-key)
                     (let [ctx  (search.impl/search-context
                                 (merge base {:search-engine :search.engine/semantic
                                              :search-string search-string
                                              :vector-search {:strategy strategy}}
                                        (options.tu/filter-options filter-key filter-case)))
                           hits (semantic.tu/query-index ctx)]
                       (is (= expected (into #{} (map :id) hits)))))))))))))))
