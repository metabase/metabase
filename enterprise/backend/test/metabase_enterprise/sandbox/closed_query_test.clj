(ns metabase-enterprise.sandbox.closed-query-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.sandbox.closed-query :as closed-query]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor :as qp]
   [metabase.query-processor.inline-references :as qp.inline-references]
   [metabase.test :as mt]))

(defn- table [mp table-name]
  (lib/query mp (lib.metadata/table mp (mt/id table-name))))

(defn- field [mp table-name field-name]
  (lib.metadata/field mp (mt/id table-name field-name)))

(defn- venues-at-price-4 [mp]
  (lib/filter (table mp :venues) (lib/= (field mp :venues :price) 4)))

(defn- card [id query]
  {:id id, :name (str "Card " id), :type :question, :database-id (mt/id), :dataset-query (dissoc query :lib/metadata)})

(defn- with-cards [mp & cards]
  (reduce (fn [mp card-fn]
            (lib.tu/mock-metadata-provider mp {:cards [(card-fn mp)]}))
          mp
          cards))

(defn- with-tag [query tag-name changes]
  (lib/with-template-tags query (mapv #(cond-> % (= tag-name (:name %)) (merge changes))
                                      (lib/template-tags query))))

(defn- without-referenced-entities [query]
  (lib/query (mt/metadata-provider) query))

(deftest ^:parallel close-test
  (testing "an MBQL query returns its expansion and the columns of the original"
    (let [mp     (with-cards (mt/metadata-provider) #(card 1 (venues-at-price-4 %)))
          query  (lib/query mp (lib.metadata/card mp 1))
          result (closed-query/close query)]
      (is (= #{:query :columns} (set (keys result))))
      (is (empty? (lib/all-source-card-ids (:query result))))
      (is (= (map :name (mt/cols (qp/process-query query)))
             (map :name (:columns result))))
      (is (= (mt/rows (qp/process-query query))
             (mt/rows (qp/process-query (without-referenced-entities (:query result))))))))
  (testing "a native query's columns are unknown until it runs"
    (let [query (-> (lib/native-query (mt/metadata-provider) "SELECT * FROM VENUES WHERE PRICE = {{price}}")
                    (with-tag "price" {:type :number, :default "4"}))]
      (is (=? {:query some?, :columns nil} (closed-query/close query)))))
  (testing "a native query with a required variable that has no value closes, with no columns"
    (let [query (-> (lib/native-query (mt/metadata-provider) "SELECT * FROM VENUES WHERE PRICE = {{price}}")
                    (with-tag "price" {:type :number, :required true}))]
      (is (=? {:query some?, :columns nil} (closed-query/close query))))))

(defn- close-failure [query]
  (try
    (closed-query/close query)
    nil
    (catch clojure.lang.ExceptionInfo e
      {:message (ex-message e), :data (ex-data e)})))

(deftest ^:parallel refusal-test
  ;; Each case has its own card IDs: mock cards layered on one base provider can leak into its cache.
  (let [base (mt/metadata-provider)]
    (doseq [[description message data query]
            [["a deleted card"
              "Cannot close the query: the question with ID 1 does not exist."
              {:status-code 400, :reference {:kind :card, :id 1}}
              (without-referenced-entities
               (let [mp (with-cards base #(card 1 (venues-at-price-4 %)))]
                 (lib/query mp (lib.metadata/card mp 1))))]
             ["a deleted metric"
              "Cannot close the query: the metric with ID 1 does not exist."
              {:status-code 400, :reference {:kind :metric, :id 1}}
              (without-referenced-entities
               (let [mp (lib.tu/mock-metadata-provider
                         base {:cards [(assoc (card 1 (lib/aggregate (venues-at-price-4 base) (lib/count)))
                                              :type :metric)]})]
                 (lib/aggregate (table mp :venues) (lib.metadata/metric mp 1))))]
             ["a deleted snippet"
              "Cannot close the query: the snippet with ID 1 does not exist."
              {:status-code 400, :reference {:kind :snippet, :id 1}}
              (without-referenced-entities
               (lib/native-query (lib.tu/mock-metadata-provider
                                  base {:native-query-snippets [{:id 1, :name "cheap", :content "PRICE = 1"}]})
                                 "SELECT * FROM VENUES WHERE {{snippet: cheap}}"))]
             ["cards whose card tags refer to each other"
              "Cannot close the query: the question “Card 2” refers to itself."
              {:status-code 400, :reference {:kind :card, :id 2}}
              (lib/native-query (lib.tu/mock-metadata-provider
                                 base {:cards [(card 2 (lib/native-query base "SELECT * FROM {{#3}} AS b"))
                                               (card 3 (lib/native-query base "SELECT * FROM {{#2}} AS a"))]})
                                "SELECT * FROM {{#2}} AS a")]
             ["a snippet tag naming no snippet"
              "Cannot close the query: {{snippet: cheap}} does not name a snippet or a question."
              {:status-code 400}
              (lib/native-query base "SELECT * FROM VENUES WHERE {{snippet: cheap}}")]
             ["a card whose SQL contains template syntax"
              (str "Cannot close the query: the SQL of the question “Card 4” contains double braces or brackets, which a"
                   " sandbox query would read as variables.")
              {:status-code 400, :reference {:kind :card, :id 4}}
              (lib/native-query (with-cards base
                                  #(card 4 (lib/filter (table % :venues) (lib/= (field % :venues :name) "{{name}}"))))
                                "SELECT * FROM {{#4}} AS v")]
             ["a card with a date filter default"
              (str "Cannot close the query: the question “Card 5” contains a date filter with a default, which closing"
                   " does not support.")
              {:status-code 400, :reference {:kind :card, :id 5}}
              (lib/native-query (with-cards base
                                  #(card 5 (-> (lib/native-query % "SELECT * FROM CHECKINS WHERE {{date}}")
                                               (with-tag "date" {:type :dimension, :widget-type :date/all-options
                                                                 :field-id (mt/id :checkins :date)
                                                                 :default "past30days"}))))
                                "SELECT * FROM {{#5}} AS c")]
             ["a malformed snippet"
              #"Cannot close the query: .+"
              {:status-code 400}
              (lib/native-query (lib.tu/mock-metadata-provider
                                 base {:native-query-snippets [{:id 1, :name "unbalanced"
                                                                :content "PRICE = 1 [[AND ID = {{id}}"}]})
                                "SELECT * FROM VENUES WHERE {{snippet: unbalanced}}")]
             ["an invalid measure"
              "Cannot close the query: Measure 1 has no aggregation defined."
              {:status-code 400}
              (let [mp (lib.tu/mock-metadata-provider
                        base {:measures [{:id 1, :name "No aggregation", :table-id (mt/id :venues)
                                          :definition (table base :venues)}]})]
                (lib/aggregate (table mp :venues) (lib.metadata/measure mp 1)))]]]
      (testing description
        (let [failure (close-failure query)]
          (is (=? {:message message, :data data} failure))
          (when-not (:reference data)
            (is (not (contains? (:data failure) :reference)))))))))

(deftest qp-error-is-not-a-refusal-test
  (testing "an error that is not a refusal propagates unchanged"
    (mt/with-dynamic-fn-redefs [qp.inline-references/inline-references
                                (fn [_query] (throw (ex-info "Boom" {:type :qp})))]
      (let [failure (close-failure (venues-at-price-4 (mt/metadata-provider)))]
        (is (=? {:message "Boom", :data {:type :qp}} failure))
        (is (not (contains? (:data failure) :status-code)))))))

(deftest unreadable-reference-is-a-403-test
  (mt/with-dynamic-fn-redefs [qp.inline-references/inline-references
                              (fn [_query]
                                (throw (ex-info "You do not have permissions to view Card 1."
                                                {:type      :missing-required-permissions
                                                 :reason    :unreadable-reference
                                                 :reference {:kind :card, :id 1}})))]
    (is (=? {:message "Cannot close the query: You do not have permissions to view Card 1."
             :data    {:status-code 403, :reference {:kind :card, :id 1}}}
            (close-failure (venues-at-price-4 (mt/metadata-provider)))))))
