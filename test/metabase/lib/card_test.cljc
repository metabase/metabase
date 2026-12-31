(ns metabase.lib.card-test
  (:require
   #?@(:cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [medley.core :as m]
   [metabase.lib.breakout-test]
   [metabase.lib.card :as lib.card]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.calculation :as lib.metadata.calculation]
   [metabase.lib.metadata.result-metadata :as lib.metadata.result-metadata]
   [metabase.lib.options :as lib.options]
   [metabase.lib.ref :as lib.ref]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.macros :as lib.tu.macros]
   [metabase.lib.test-util.mocks-31368 :as lib.tu.mocks-31368]
   [metabase.lib.test-util.mocks-31769 :as lib.tu.mocks-31769]
   [metabase.lib.test-util.notebook-helpers :as lib.tu.notebook]
   [metabase.util :as u]
   [metabase.util.malli :as mu]))

(comment lib/keep-me)

#?(:cljs (comment metabase.test-runner.assert-exprs.approximately-equal/keep-me))

(deftest ^:parallel source-card-infer-metadata-test
  (testing "We should be able to calculate metadata for a Saved Question missing results_metadata"
    (let [query (lib.tu/query-with-source-card)]
      (is (=? [{:id                       (meta/id :checkins :user-id)
                :name                     "USER_ID"
                :lib/source               :source/card
                :lib/source-column-alias  "USER_ID"
                :lib/desired-column-alias "USER_ID"}
               {:name                     "count"
                :lib/source               :source/card
                :lib/source-column-alias  "count"
                :lib/desired-column-alias "count"}]
              (lib/returned-columns query)))
      (testing `lib/display-info
        (is (=? [{:name                   "USER_ID"
                  :display-name           "User ID"
                  :table                  {:name         "My Card"
                                           :display-name "My Card"}
                  :effective-type         :type/Integer
                  :semantic-type          :type/FK
                  :is-calculated          false
                  :is-from-previous-stage false
                  :is-implicitly-joinable false
                  :is-from-join           false}
                 {:name                   "count"
                  :display-name           "Count"
                  :table                  {:name         "My Card"
                                           :display-name "My Card"}
                  :effective-type         :type/Integer
                  :is-from-previous-stage false
                  :is-from-join           false
                  :is-calculated          false
                  :is-implicitly-joinable false}]
                (for [col (lib/returned-columns query)]
                  (lib/display-info query col))))))))

(deftest ^:parallel card-source-query-metadata-test
  (doseq [metadata [(:venues (lib.tu/mock-cards))
                    ;; in some cases [the FE unit tests are broken] the FE is transforming the metadata like this, not
                    ;; sure why but handle it anyway
                    ;; (#29739)
                    (set/rename-keys (:venues (lib.tu/mock-cards)) {:result-metadata :fields})]]
    (testing (str "metadata = \n" (u/pprint-to-str metadata))
      (let [query {:lib/type     :mbql/query
                   :lib/metadata (lib.tu/mock-metadata-provider
                                  meta/metadata-provider
                                  {:cards [metadata]})
                   :database     (meta/id)
                   :stages       [{:lib/type    :mbql.stage/mbql
                                   :source-card (:id metadata)}]}]
        (is (=? (for [col (get-in (lib.tu/mock-cards) [:venues :result-metadata])]
                  (-> col
                      (assoc :lib/source :source/card)
                      (dissoc :fk-target-field-id)))
                (lib/returned-columns query)))))))

(deftest ^:parallel card-results-metadata-merge-metadata-provider-metadata-test
  (testing "Merge metadata from the metadata provider into result-metadata (#30046)"
    (let [query (lib.tu/query-with-source-card-with-result-metadata)]
      (is (=? [{:lib/type                 :metadata/column
                :id                       (meta/id :checkins :user-id)
                :table-id                 (meta/id :checkins)
                :semantic-type            :type/FK
                :lib/desired-column-alias "USER_ID"}
               {:lib/type :metadata/column
                :name     "count"}]
              (lib/returned-columns query))))))

(defn- from [src cols]
  (for [col cols]
    (assoc col :lib/source src)))

(defn- implicitly-joined [cols]
  (from :source/implicitly-joinable cols))

(defn- explicitly-joined [cols]
  (from :source/joins cols))

(defn- cols-of [table]
  (for [col (meta/fields table)]
    (meta/field-metadata table col)))

(deftest ^:parallel columns-mapped-to-same-field-id-stay-distinct-test
  (testing "distinct-named columns all mapped to the same field id remain separate columns (metabase#33427)"
    (let [rm (for [[i n] (map-indexed vector ["A" "B" "C"])]
               (assoc (meta/field-metadata :orders :id)
                      :name         n
                      :display-name (str "ID" (inc i))))
          mp (lib.tu/mock-metadata-provider
              meta/metadata-provider
              {:cards [{:id              1
                        :name            "M"
                        :database-id     (meta/id)
                        :dataset-query   (lib.tu/native-query)
                        :result-metadata (vec rm)}]})
          q  (lib/query mp (lib.metadata/card mp 1))]
      (is (= 3 (count (lib/returned-columns q))))
      (is (= ["ID1" "ID2" "ID3"]
             (map #(:display-name (lib/display-info q %)) (lib/returned-columns q)))))))

(defn- sort-cols [cols]
  (sort-by (juxt :id :name :lib/join-alias :lib/desired-column-alias) cols))

(deftest ^:parallel visible-columns-use-result-metadata-test
  (testing "visible-columns should use a model's `:result-metadata` (regardless of what's actually in the model)"
    (let [venues-query (lib/query
                        (lib.tu/mock-metadata-provider
                         meta/metadata-provider
                         {:cards [(assoc (:orders (lib.tu/mock-cards)) :type :model, :dataset-query (lib.tu/venues-query))]})
                        (:orders (lib.tu/mock-cards)))]
      (is (=? (->> (cols-of :orders)
                   sort-cols)
              (sort-cols (get-in (lib.tu/mock-cards) [:orders :result-metadata]))))
      (is (=? (->> (concat (from :source/card (cols-of :orders))
                           (implicitly-joined (cols-of :people))
                           (implicitly-joined (cols-of :products)))
                   sort-cols)
              (sort-cols (lib/visible-columns venues-query)))))))

(deftest ^:parallel returned-columns-31769-test
  (testing "Cards with joins should return correct column metadata/refs (#31769)"
    (let [metadata-provider (lib.tu.mocks-31769/mock-metadata-provider meta/metadata-provider meta/id)
          card              (lib.metadata/card metadata-provider 1)
          q                 (:dataset-query card)
          cols              (lib/returned-columns q)]
      (is (=? [{:name                         "CATEGORY"
                :lib/source                   :source/joins
                :lib/breakout?                true
                :lib/source-column-alias      "CATEGORY"
                :lib/join-alias "Products"
                :lib/desired-column-alias     "Products__CATEGORY"}
               {:name                     "count"
                :lib/source               :source/aggregations
                :lib/source-column-alias  "count"
                :lib/desired-column-alias "count"}]
              cols))
      (is (=? [[:field {:join-alias "Products"} (meta/id :products :category)]
               [:aggregation {} string?]]
              (map lib.ref/ref cols))))))

(deftest ^:parallel returned-columns-31769-source-card-test
  (testing "Queries with `:source-card`s with joins should return correct column metadata/refs (#31769)"
    (let [metadata-provider (lib.tu.mocks-31769/mock-metadata-provider)
          card              (lib.metadata/card metadata-provider 1)
          q                 (lib/query metadata-provider card)
          cols              (lib/returned-columns q)]
      (testing ":lib/desired-column-alias in previous stage (or source Card) becomes :lib/source-column-alias in next stage (see below)"
        (is (=? [{:lib/desired-column-alias "Products__CATEGORY"}
                 {:lib/desired-column-alias "count"}]
                (lib/returned-columns (lib/query metadata-provider (:dataset-query card))))))
      (is (=? [{:name                     "CATEGORY"
                :lib/source               :source/card
                :lib/source-column-alias  "Products__CATEGORY"
                :lib/desired-column-alias "Products__CATEGORY"}
               {:name                     "count"
                :lib/source               :source/card
                :lib/source-column-alias  "count"
                :lib/desired-column-alias "count"}]
              cols))
      (is (=? [[:field {:base-type :type/Text} "Products__CATEGORY"]
               [:field {:base-type :type/Integer} "count"]]
              (map lib.ref/ref cols))))))

(deftest ^:parallel returned-columns-31769-source-card-previous-stage-test
  (testing "Queries with `:source-card`s with joins in the previous stage should return correct column metadata/refs (#31769)"
    (let [metadata-provider (lib.tu.mocks-31769/mock-metadata-provider)
          card              (lib.metadata/card metadata-provider 1)
          q                 (-> (lib/query metadata-provider card)
                                lib/append-stage)
          cols              (lib/returned-columns q)]
      (is (=? [{:name                     "CATEGORY"
                :lib/source               :source/previous-stage
                :lib/source-column-alias  "Products__CATEGORY"
                :lib/desired-column-alias "Products__CATEGORY"}
               {:name                     "count"
                :lib/source               :source/previous-stage
                :lib/source-column-alias  "count"
                :lib/desired-column-alias "count"}]
              cols))
      (is (=? [[:field {:base-type :type/Text} "Products__CATEGORY"]
               [:field {:base-type :type/Integer} "count"]]
              (map lib.ref/ref cols))))))

(deftest ^:parallel card-source-query-visible-columns-test
  (testing "Explicitly joined fields do not also appear as implictly joinable"
    (let [base       (lib/query meta/metadata-provider (meta/table-metadata :orders))
          join       (lib/join-clause (meta/table-metadata :products)
                                      [(lib/= (lib/ref (meta/field-metadata :orders :product-id))
                                              (lib/ref (meta/field-metadata :products :id)))])
          query      (lib/join base join)]
      (is (=? (->> (concat (from :source/table-defaults (cols-of :orders))
                           (explicitly-joined (cols-of :products)))
                   sort-cols
                   (map #(dissoc % :name)))
              (->> query lib.metadata.calculation/returned-columns sort-cols)))
      (is (=? (->> (concat (from :source/table-defaults (cols-of :orders))
                           (explicitly-joined (cols-of :products))
                           (implicitly-joined (cols-of :people)))
                   sort-cols)
              (->> query lib.metadata.calculation/visible-columns sort-cols)))
      ;; TODO: Currently if the source-card has an explicit join for a table, those fields will also be duplicated as
      ;; implicitly joinable columns. That should be fixed and this test re-enabled. #33565
      #_(testing "even on nested queries"
          (let [card     (lib.tu/mock-card query)
                provider (lib.tu/metadata-provider-with-mock-card card)
                nested   (lib/query provider (lib.metadata/card provider 1))]
            (is (=? (->> (concat (from :source/card (cols-of :orders))
                                 (from :source/card (cols-of :products)))
                         (map #(dissoc % :id :table-id))
                         sorted)
                    (->> nested lib.metadata.calculation/returned-columns sorted)))
            (is (=? (->> (concat (from :source/card (cols-of :orders))
                                 (from :source/card (cols-of :products)))
                         (map #(dissoc % :id :table-id))
                         (concat (from :source/implicitly-joinable (cols-of :people)))
                         sorted)
                    (->> nested lib.metadata.calculation/visible-columns sorted))))))))

(deftest ^:parallel display-name-of-joined-cards-is-clean-test
  (testing "We get proper field names rather than ids (#27323)"
    (let [query (lib/query (lib.tu/metadata-provider-with-mock-cards) (:products (lib.tu/mock-cards)))
          people-card (:people (lib.tu/mock-cards))
          lhs (m/find-first (comp #{"ID"} :name) (lib/join-condition-lhs-columns query 0 people-card nil nil))
          rhs (m/find-first (comp #{"ID"} :name) (lib/join-condition-rhs-columns query 0 people-card nil nil))
          join-clause (lib/join-clause people-card [(lib/= lhs rhs)])
          query (lib/join query join-clause)
          filter-col (m/find-first #(and (= (:lib/join-alias %) "Mock people card")
                                         (= (:lib/source-column-alias %) "ID"))
                                   (lib/filterable-columns query))
          _ (assert (some? filter-col) "Failed to find filter column")
          query (-> query
                    (lib/filter (lib/= filter-col 1))
                    (lib/aggregate (lib/distinct filter-col))
                    (as-> $q (lib/breakout $q (m/find-first (comp #{"SOURCE"} :name)
                                                            (lib/breakoutable-columns $q)))))]
      ;; we always use LONG display names when the column came from a previous stage.
      (is (= ["Mock people card → Source"
              "Distinct values of Mock people card → ID"]
             (map #(lib/display-name query %) (lib/returned-columns query))))
      (is (= ["Mock people card → ID is 1"]
             (map #(lib/display-name query %) (lib/filters query)))))))

(deftest ^:parallel card-display-info-test
  (testing "Cards with joins should return correct column metadata/refs (#31769)"
    (let [query (lib.tu.mocks-31769/query)
          card-1  (lib.metadata/card query 1)
          card-2  (lib.metadata/card query 2)]
      (is (= {:name "Card 1", :display-name "Card 1", :long-display-name "Card 1", :is-source-card true}
             (lib/display-info query card-1)))
      (is (= {:name "Card 2", :display-name "Card 2", :long-display-name "Card 2"}
             (lib/display-info query card-2)))
      (is (= {:name "Card 1", :display-name "Card 1", :long-display-name "Card 1", :is-source-card true, :metric? true}
             (lib/display-info query (assoc card-1 :type :metric)))))))

(deftest ^:parallel ->card-metadata-column-test
  (testing ":effective-type is set for columns coming from an aggregation in a card (#47184)"
    (let [col {:lib/type :metadata/column
               :base-type :type/Integer
               :semantic-type :type/Quantity
               :name "count"
               :lib/source :source/aggregations}
          card-id 176
          field nil
          expected-col {:lib/type :metadata/column
                        :base-type :type/Integer
                        :effective-type :type/Integer
                        :semantic-type :type/Quantity
                        :name "count"
                        :lib/card-id 176
                        :lib/source :source/card
                        :lib/source-column-alias "count"
                        :fk-target-field-id nil}]
      (is (=? expected-col
              (#'lib.card/->card-metadata-column col card-id field))))))

(deftest ^:parallel source-card-type-test
  (is (= :model (lib.card/source-card-type (lib.tu/query-with-source-model))))
  (is (= :question (lib.card/source-card-type (lib.tu/query-with-source-card))))
  (is (nil? (lib.card/source-card-type (lib/query meta/metadata-provider (meta/table-metadata :orders))))))

(deftest ^:parallel source-card-is-model?-test
  (is (lib.card/source-card-is-model? (lib.tu/query-with-source-model)))
  (is (not (lib.card/source-card-is-model? (lib.tu/query-with-source-card))))
  (is (not (lib.card/source-card-is-model? (lib/query meta/metadata-provider (meta/table-metadata :orders))))))

(defn preserve-edited-metadata-test-mock-metadata-provider
  "Metadata provider with four Cards:

  - 1 is an MBQL model for VENUES

  - 2 uses 1 as its source

  - 3 is a native query model for VENUES

  - 4 uses 3 as its source

  Specify either `result-metadata-style` OR `result-metadata-fn`. Cards have attached `:result-metadata` from
  `result-metadata-fn` or the function associated with `result-metadata-style`."
  [{:keys [result-metadata-style result-metadata-fn]}]
  (let [result-metadata-fn (or result-metadata-fn
                               (case result-metadata-style
                                 ::lib-returned-columns lib.metadata.calculation/returned-columns
                                 ::lib-expected-columns lib.metadata.result-metadata/returned-columns
                                 ::legacy-snake-case-qp (mu/fn :- [:sequential :map]
                                                          [query]
                                                          (for [col (lib.metadata.result-metadata/returned-columns query)]
                                                            (-> col
                                                                (update-keys (fn [k]
                                                                               (cond-> k
                                                                                 (simple-keyword? k) u/->snake_case_en)))
                                                                (dissoc :lib/type))))))]
    (as-> meta/metadata-provider mp
      (lib.tu/mock-metadata-provider
       mp
       {:cards [(let [query {:database (meta/id)
                             :type     :query
                             :query    {:source-table (meta/id :venues)}}]
                  {:id              1
                   :dataset-query   query
                   :result-metadata (result-metadata-fn (lib/query mp query))
                   :type            :model})]})
      (lib.tu/mock-metadata-provider
       mp
       {:cards [(let [query {:database (meta/id)
                             :type     :query
                             :query    {:source-table
                                        "card__1"}}]
                  {:id              2
                   :dataset-query   query
                   :result-metadata (result-metadata-fn (lib/query mp query))})
                (let [query {:database (meta/id)
                             :type     :native
                             :native   {:query "select * from venues"}}]
                  {:id              3
                   :database-id     (meta/id)
                   :name            "native-model"
                   :type            :model
                   :dataset-query   query
                   :result-metadata (for [col (result-metadata-fn (lib/query mp (meta/table-metadata :venues)))]
                                      (dissoc col :id :table-id :table_id))})]})
      (lib.tu/mock-metadata-provider
       mp
       {:cards [(let [query {:database (meta/id)
                             :type     :query
                             :query    {:source-table "card__3"}}]
                  {:id              4
                   :database-id     (meta/id)
                   :name            "native-nested"
                   :dataset-query   query
                   :result-metadata (result-metadata-fn (lib/query mp query))})]}))))

;;; adapted from [[metabase.queries-rest.api.card-test/model-card-test-2]]
(deftest ^:parallel preserve-edited-metadata-test
  (testing "Cards preserve their edited metadata"
    (doseq [result-metadata-style [::lib-returned-columns ::lib-expected-columns ::legacy-snake-case-qp]]
      (testing (str "result metadata style = " (name result-metadata-style))
        (let [mp (preserve-edited-metadata-test-mock-metadata-provider {:result-metadata-style result-metadata-style})]
          (letfn [(only-user-edits [col]
                    (select-keys
                     (update-keys col u/->kebab-case-en)
                     [:name :description :display-name :semantic-type]))
                  (base-type->semantic-type [base-type]
                    (condp #(isa? %2 %1) base-type
                      :type/Integer :type/Quantity
                      :type/Float   :type/Cost
                      :type/Text    :type/Name
                      base-type))
                  (add-user-edits [cols]
                    (let [display-name-key  (if (= result-metadata-style ::legacy-snake-case-qp)
                                              :display_name
                                              :display-name)
                          base-type-key     (if (= result-metadata-style ::legacy-snake-case-qp)
                                              :base_type
                                              :base-type)
                          semantic-type-key (if (= result-metadata-style ::legacy-snake-case-qp)
                                              :semantic_type
                                              :semantic-type)]
                      (for [col cols]
                        (assoc col
                               :description      "user description"
                               display-name-key  "user display name"
                               semantic-type-key (base-type->semantic-type (get col base-type-key)))))
                    (map merge
                         cols
                         (repeat {:description "user description"
                                  (if (= result-metadata-style ::legacy-snake-case-qp)
                                    :display_name
                                    :display-name)
                                  "user display name"})
                         (map (if (= result-metadata-style ::legacy-snake-case-qp)
                                (comp
                                 (fn [x] {:semantic_type x})
                                 base-type->semantic-type
                                 :base_type)
                                (comp
                                 (fn [x] {:semantic-type x})
                                 base-type->semantic-type
                                 :base-type))
                              cols)))]
            (doseq [[query-type card-id nested-id] [[:mbql   1 2]
                                                    [:native 3 4]]]
              (testing (str "query type = " query-type " Model card id = " card-id)
                (let [metadata    (:result-metadata (lib.metadata/card mp card-id))
                      ;; simulate updating metadat with user changed stuff
                      user-edited (add-user-edits metadata)
                      edited-mp   (lib.tu/merged-mock-metadata-provider
                                   mp
                                   {:cards [{:id              card-id
                                             :result-metadata user-edited}]})]
                  (testing "card result metadata"
                    (is (=? [{:name "ID",          :description "user description", :display-name "user display name", :semantic-type :type/Quantity}
                             {:name "NAME",        :description "user description", :display-name "user display name", :semantic-type :type/Name}
                             {:name "CATEGORY_ID", :description "user description", :display-name "user display name", :semantic-type :type/Quantity}
                             {:name "LATITUDE",    :description "user description", :display-name "user display name", :semantic-type :type/Cost}
                             {:name "LONGITUDE",   :description "user description", :display-name "user display name", :semantic-type :type/Cost}
                             {:name "PRICE",       :description "user description", :display-name "user display name", :semantic-type :type/Quantity}]
                            (map #(update-keys % u/->kebab-case-en)
                                 (:result-metadata (lib.metadata/card edited-mp card-id))))))
                  (testing "user edits are preserved in card"
                    (is (=? [{:name "ID",          :description "user description", :display-name "user display name", :semantic-type :type/Quantity}
                             {:name "NAME",        :description "user description", :display-name "user display name", :semantic-type :type/Name}
                             {:name "CATEGORY_ID", :description "user description", :display-name "user display name", :semantic-type :type/Quantity}
                             {:name "LATITUDE",    :description "user description", :display-name "user display name", :semantic-type :type/Cost}
                             {:name "LONGITUDE",   :description "user description", :display-name "user display name", :semantic-type :type/Cost}
                             {:name "PRICE",       :description "user description", :display-name "user display name", :semantic-type :type/Quantity}]
                            (lib.metadata.calculation/returned-columns (lib/query edited-mp (lib.metadata/card edited-mp card-id))))))
                  (testing "nested queries flow user edits"
                    (testing (str "in card id = " nested-id)
                      (let [query (lib/query edited-mp (lib.metadata/card edited-mp nested-id))]
                        (testing query-type
                          (is (= (map only-user-edits user-edited)
                                 (->> (lib.metadata.calculation/returned-columns query)
                                      (map only-user-edits))))
                          (testing "with columns that shadow columns in the model"
                            ;; actually ok if description comes back as nil, it's just not ok if it comes back as "user
                            ;; description"
                            (is (=? [{:name "ID", :display-name "ID", :description (symbol "nil #_\"key is not present.\"")}]
                                    (lib.metadata.calculation/returned-columns
                                     (as-> query query
                                       (lib/expression query "ID" 1)
                                       (lib/with-fields query [(lib/expression-ref query "ID")])))))))))
                    (testing "ad-hoc query"
                      (let [query (lib/query edited-mp (:dataset-query (lib.metadata/card edited-mp nested-id)))]
                        (is (= (map only-user-edits user-edited)
                               (->> (lib.metadata.calculation/returned-columns query)
                                    (map only-user-edits))))
                        (testing "with columns that shadow columns in the model"
                          (is (=? [{:name "ID", :display-name "ID", :description (symbol "nil #_\"key is not present.\"")}]
                                  (lib.metadata.calculation/returned-columns
                                   (as-> query query
                                     (lib/expression query "ID" 1)
                                     (lib/with-fields query [(lib/expression-ref query "ID")]))))))))))))))))))

(deftest ^:parallel question-on-model-returned-columns-test
  (testing "in the browser, the metadata of a Card may not have a query"
    (let [mp (lib.tu/mock-metadata-provider
              meta/metadata-provider
              {:cards [{:id 1, :name "Card 1", :database-id (meta/id)}]})]
      (is (nil? (lib.card/card-returned-columns mp (lib.metadata/card mp 1))))))
  (testing "question sourcing a model gets model metadata merged in"
    (let [venues-query (lib/query meta/metadata-provider (meta/table-metadata :venues))
          model-result-metadata (mapv #(assoc % :display-name "Custom" :description "model desc")
                                      (lib/returned-columns venues-query))
          mp (lib.tu/mock-metadata-provider
              meta/metadata-provider
              {:cards [{:id 1
                        :name "Source Model"
                        :type :model
                        :database-id (meta/id)
                        :dataset-query venues-query
                        :result-metadata model-result-metadata}]})
          card-2-query (lib/query mp (lib.metadata/card mp 1))
          mp2 (lib.tu/mock-metadata-provider
               mp
               {:cards [{:id 2
                         :name "Question"
                         :type :question
                         :database-id (meta/id)
                         :dataset-query card-2-query
                         :result-metadata (lib/returned-columns card-2-query)}]})
          cols (lib.card/card-returned-columns mp2 (lib.metadata/card mp2 2))]
      (is (every? #(= "Custom" (:display-name %)) cols))
      (is (every? #(= "model desc" (:description %)) cols)))))

(deftest ^:parallel card->underlying-query-attaches-result-metadata-test
  (let [venues-query (lib/query meta/metadata-provider (meta/table-metadata :venues))
        result-meta (lib/returned-columns venues-query)
        mp (lib.tu/mock-metadata-provider
            meta/metadata-provider
            {:cards [{:id 1
                      :name "My Card"
                      :type :question
                      :database-id (meta/id)
                      :dataset-query venues-query
                      :result-metadata result-meta}]})
        card (lib.metadata/card mp 1)
        underlying (lib.card/card->underlying-query mp card)
        last-stage (last (:stages underlying))]
    (testing "result-metadata is attached as :lib/stage-metadata on the last stage"
      (is (some? (:lib/stage-metadata last-stage)))
      (is (= (count result-meta)
             (count (:columns (:lib/stage-metadata last-stage)))))))
  (testing "multi-stage query: metadata attaches to the last stage, not the first"
    (let [two-stage-query (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                              lib/append-stage)
          result-meta (lib/returned-columns two-stage-query)
          mp (lib.tu/mock-metadata-provider
              meta/metadata-provider
              {:cards [{:id 1
                        :name "Two Stage Card"
                        :type :question
                        :database-id (meta/id)
                        :dataset-query two-stage-query
                        :result-metadata result-meta}]})
          card (lib.metadata/card mp 1)
          underlying (lib.card/card->underlying-query mp card)
          stages (:stages underlying)]
      (is (nil? (:lib/stage-metadata (first stages))))
      (is (some? (:lib/stage-metadata (last stages)))))))

(deftest ^:parallel display-names-of-card-columns-are-final-test
  (testing "the display names of the columns of a Card include the names of joins inside the Card"
    (doseq [card-type [:question :model]]
      (testing card-type
        (let [query (lib.tu.mocks-31368/query-with-legacy-source-card true card-type)]
          (is (=? {:name                      "CATEGORY"
                   :display-name              "Products → Category"
                   :lib/original-display-name "Products → Category"
                   :effective-type            :type/Text}
                  (m/find-first #(= (:name %) "CATEGORY")
                                (lib/returned-columns query)))))))))

(deftest ^:parallel do-not-propagate-lib-expression-names-from-cards-test
  (testing "Columns coming from a source card should not propagate :lib/expression-name"
    (let [q1           (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                           (lib/with-fields [(meta/field-metadata :venues :price)])
                           (lib/expression "double-price" (lib/* (meta/field-metadata :venues :price) 2)))
          q1-cols      (lib/returned-columns q1)
          _            (is (=? [{:name "PRICE"}
                                {:name "double-price", :lib/expression-name "double-price"}]
                               q1-cols)
                           "Sanity check: Card metadata is allowed to include :lib/expression-name")
          mp           (lib.tu/mock-metadata-provider
                        meta/metadata-provider
                        ;; note the missing `dataset-query`!! This means we fall back to `:fields` (this is the key
                        ;; used by the FE)
                        {:cards [{:id          1
                                  :database-id (meta/id)
                                  :fields      q1-cols}]})
          card         (lib.metadata/card mp 1)
          q2           (lib/query mp card)
          double-price (lib.tu.notebook/find-col-with-spec q2 (lib/returned-columns q2 card) {} {:display-name "double-price"})]
      (testing "metadata should not include :lib/expression-name"
        (is (=? {:lib/expression-name (symbol "nil #_\"key is not present.\"")}
                double-price))))))

(deftest ^:parallel card-with-join-visible-columns-test
  (let [q1   (lib.tu.macros/mbql-query reviews
               {:joins       [{:source-table $$products
                               :condition    [:= $product-id &Products.products.id]
                               :alias        "Products"
                               :fields       :all}]
                :aggregation [[:distinct &Products.products.id]]
                :breakout    [&Products.!month.products.created-at]})
        mp   (lib.tu/mock-metadata-provider
              meta/metadata-provider
              {:cards [{:id 1, :dataset-query q1}]})
        card (lib.metadata/card mp 1)
        q2   (lib/query mp card)]
    (testing (str "returned-columns for a card should NEVER return `:lib/join-alias`, because the join"
                  " happened within the Card itself.")
      (is (=? [{:name                             "CREATED_AT"
                :display-name                     "Products → Created At: Month"
                :lib/card-id                      1
                :lib/source                       :source/card
                :lib/original-join-alias          "Products"
                :lib/join-alias     (symbol "nil #_\"key is not present.\"")
                :lib/temporal-unit (symbol "nil #_\"key is not present.\"")
                :inherited-temporal-unit          :month}
               {:name                         "count"
                :display-name                 "Distinct values of Products → ID"
                :lib/card-id                  1
                :lib/source                   :source/card
                :lib/original-join-alias      (symbol "nil #_\"key is not present.\"")
                :lib/join-alias (symbol "nil #_\"key is not present.\"")}]
              (lib/returned-columns q2 card))))))

(deftest ^:parallel do-not-propagate-breakout?-test
  (is (=? [{:name          "USER_ID"
            :lib/source    :source/card
            :lib/breakout? false}
           {:name          "count"
            :lib/source    :source/card
            :lib/breakout? false}]
          (lib/returned-columns (lib.tu/query-with-source-card)))))

(deftest ^:parallel propagate-crazy-long-identifiers-from-card-metadata-test
  (testing "respect crazy-long identifiers in card metadata (we need to use these to refer to native columns in the second stage) (#47584)"
    (let [mp (lib.tu/mock-metadata-provider
              meta/metadata-provider
              {:cards [{:id              1
                        :dataset-query   {:type     :native
                                          :database (meta/id)
                                          :native   {:query "SELECT *"}}
                        :result-metadata [{:base_type             :type/Text
                                           :database_type         "CHARACTER VARYING"
                                           :display_name          "Total_number_of_people_from_each_state_separated_by_state_and_then_we_do_a_count"
                                           :effective_type        :type/Text
                                           :name                  "Total_number_of_people_from_each_state_separated_by_state_and_then_we_do_a_count"
                                           :lib/source            :source/native}]}]})
          query (-> (lib/query mp (lib.metadata/card mp 1))
                    lib/append-stage)]
      (testing "card returned columns"
        (is (=? [{:lib/source               :source/card
                  :lib/source-column-alias  "Total_number_of_people_from_each_state_separated_by_state_and_then_we_do_a_count"
                  :lib/desired-column-alias "Total_number_of_people_from_each_state_separated_by_state_and_then_we_do_a_count"}]
                (lib/returned-columns query (lib.metadata/card mp 1)))))
      (testing "first stage returned columns"
        (is (=? [{:lib/source               :source/card
                  :lib/source-column-alias  "Total_number_of_people_from_each_state_separated_by_state_and_then_we_do_a_count"
                  :lib/desired-column-alias "Total_number_of_people_from_each_state_separated_by_00028d48"}]
                (lib/returned-columns query 0))))
      (testing "second stage returned columns"
        (is (=? [{:lib/source               :source/previous-stage
                  :lib/source-column-alias  "Total_number_of_people_from_each_state_separated_by_00028d48"
                  :lib/desired-column-alias "Total_number_of_people_from_each_state_separated_by_00028d48"}]
                (lib/returned-columns query 1)))))))

(deftest ^:parallel card-returned-columns-without-remapped-columns-test
  (testing "the columns that remappings add to a Card's own results are not returned when the Card is a source"
    (doseq [[remapping remapped-column] {"internal" {:id nil, :table-id nil}
                                         "external" {:id (meta/id :categories :name), :table-id (meta/id :categories)}}]
      (testing (str remapping " remapping")
        (let [query (lib/query meta/metadata-provider (meta/table-metadata :venues))
              cols  (lib/returned-columns query)
              mp    (lib.tu/mock-metadata-provider
                     meta/metadata-provider
                     {:cards [{:id              1
                               :name            "Venues"
                               :database-id     (meta/id)
                               :dataset-query   query
                               :result-metadata (conj (mapv #(cond-> % (= (:name %) "CATEGORY_ID") (assoc :remapped-to "LABEL"))
                                                            cols)
                                                      (merge {:lib/type      :metadata/column
                                                              :name          "LABEL"
                                                              :base-type     :type/Text
                                                              :remapped-from "CATEGORY_ID"}
                                                             remapped-column))}]})]
          (is (= (map :name cols)
                 (map :name (lib.card/card-returned-columns mp (lib.metadata/card mp 1))))))))))

(deftest ^:parallel card-returned-columns-propagate-inactive-test
  (let [card-query (lib/query
                    meta/metadata-provider
                    (lib.tu.macros/mbql-query orders
                      {:fields [$id $subtotal $tax $total $created-at $quantity]
                       :joins  [{:source-table $$products
                                 :alias        "Product"
                                 :condition    [:=
                                                $orders.product-id
                                                [:field %products.id {:join-alias "Product"}]]
                                 :fields       [[:field %products.id {:join-alias "Product"}]
                                                [:field %products.title {:join-alias "Product"}]
                                                [:field %products.vendor {:join-alias "Product"}]
                                                [:field %products.price {:join-alias "Product"}]
                                                [:field %products.rating {:join-alias "Product"}]]}]}))
        mp         (-> meta/metadata-provider
                       (lib.tu/mock-metadata-provider
                        {:cards [{:id              1
                                  :dataset-query   card-query
                                  :result-metadata (lib/returned-columns card-query)}]})
                       (lib.tu/merged-mock-metadata-provider
                        {:fields (for [field-id [(meta/id :orders :tax) (meta/id :products :vendor)]]
                                   {:id field-id, :active false})}))
        query      (lib/query mp (lib.metadata/card mp 1))]
    (is (= [["ID"              true]
            ["SUBTOTAL"        true]
            ["TAX"             false]
            ["TOTAL"           true]
            ["CREATED_AT"      true]
            ["QUANTITY"        true]
            ["Product__ID"     true]
            ["Product__TITLE"  true]
            ["Product__VENDOR" false]
            ["Product__PRICE"  true]
            ["Product__RATING" true]]
           (map (juxt :lib/desired-column-alias :active)
                (lib/returned-columns query))))))

(deftest ^:parallel card-returned-columns-source-model-without-query-test
  (testing "should not throw when the source model does not have a query (metabase#68012)"
    (let [model-id 1
          model-query (lib/query meta/metadata-provider (meta/table-metadata :orders))
          mp (lib.tu/mock-metadata-provider
              meta/metadata-provider
              ;; intentionally omitting `:dataset-query`
              {:cards [{:id              model-id
                        :type            :model
                        :database-id     (meta/id)
                        :result-metadata (lib/returned-columns model-query)}]})
          question-id 2
          question-query (lib/query mp (lib.metadata/card mp model-id))
          mp (lib.tu/mock-metadata-provider
              mp
              {:cards [{:id              question-id
                        :type            :question
                        :database-id     (meta/id)
                        :dataset-query   question-query
                        :result-metadata (lib/returned-columns question-query)}]})
          adhoc-query (lib/query mp (lib.metadata/card mp question-id))]
      (is (some? (lib/returned-columns adhoc-query))))))

(deftest ^:parallel merge-model-metadata-test
  (let [result-col {:lib/type       :metadata/column
                    :name           "FOO"
                    :id             100
                    :base-type      :type/Integer
                    :effective-type :type/Integer
                    :display-name   "Sum of Foo"
                    :lib/source     :source/aggregations}
        edits      {:display-name       "Custom Foo"
                    :description        "A custom description"
                    :semantic-type      :type/Quantity
                    :settings           {:show_mini_bar true}
                    :visibility-type    :details-only
                    :fk-target-field-id 42}
        model-col  (merge result-col edits {:base-type :type/Text})]
    (testing "without result columns"
      (is (= [model-col]
             (lib.card/merge-model-metadata [] [model-col] false))))
    (testing "only what people can edit is merged"
      (is (= [(merge result-col edits)]
             (lib.card/merge-model-metadata [result-col] [model-col] false))))
    (testing "a column of another field that had the name before is another column"
      (is (= [result-col]
             (lib.card/merge-model-metadata [result-col] [(assoc model-col :id 200)] false))))
    (testing "people can also edit the :id in a native model"
      (is (= [(merge result-col edits {:id 200})]
             (lib.card/merge-model-metadata [result-col] [(assoc model-col :id 200)] true))))
    (testing "a value that the model does not have is kept"
      (is (=? [{:display-name "Sum of Foo"}]
              (lib.card/merge-model-metadata [result-col] [(assoc model-col :display-name nil)] false))))))

(defn- mock-card-provider
  "A metadata provider with a Card that has `query` and, as its saved metadata, `cols`."
  [mp card-id card-type query cols]
  (lib.tu/mock-metadata-provider
   mp
   {:cards [{:id              card-id
             :name            (str "Card " card-id)
             :type            card-type
             :database-id     (meta/id)
             :dataset-query   query
             :result-metadata cols}]}))

(defn- long-returned-columns [query]
  (binding [lib.metadata.calculation/*display-name-style* :long]
    (lib/returned-columns query)))

(defn- orders-with-products [query]
  (lib/join query (lib/join-clause (meta/table-metadata :products)
                                   [(lib/= (m/find-first #(= (:name %) "PRODUCT_ID") (lib/visible-columns query))
                                           (meta/field-metadata :products :id))])))

(defn- edit-column [cols field-id edits]
  (mapv #(cond-> % (= (:id %) field-id) (merge edits)) cols))

(deftest ^:parallel question-on-model-columns-test
  (testing "the columns of a question on a model"
    (let [orders  (lib/query meta/metadata-provider (meta/table-metadata :orders))
          total   (meta/id :orders :total)
          created (meta/id :orders :created-at)
          model   (fn [edits]
                    (mock-card-provider meta/metadata-provider 1 :model orders
                                        (edit-column (long-returned-columns orders) created edits)))
          ;; the question is saved when the model has no edits, so its own saved metadata has none
          column  (fn [mp field-id]
                    (let [query     (orders-with-products (lib/query mp (lib.metadata/card mp 1)))
                          breakout  (m/find-first #(= (:id %) field-id) (lib/breakoutable-columns query))
                          question  (lib/breakout query breakout)
                          old-query (assoc question :lib/metadata (model {}))
                          mp        (mock-card-provider mp 2 :question question (long-returned-columns old-query))]
                      (first (lib.card/card-returned-columns mp (lib.metadata/card mp 2)))))
          edits   {:display-name "Ordered on", :description "Order date"}]
      (testing "have the current metadata of the model"
        (is (=? (assoc edits :id created)
                (column (model edits) created))))
      (testing "don't have it when they are joined columns with the same name"
        (is (=? {:id           (meta/id :products :created-at)
                 :display-name "Products → Created At"}
                (column (model edits) (meta/id :products :created-at)))))
      (testing "that the model did not edit are the same as in the model"
        (is (=? {:id total, :display-name "Total"}
                (column (model edits) total)))))))

(deftest ^:parallel renamed-joined-column-of-model-test
  (testing "the name that a model gives a column of its own join is kept, except for the name of the join if the model is joined"
    (let [orders   (orders-with-products (lib/query meta/metadata-provider (meta/table-metadata :orders)))
          category (meta/id :products :category)]
      (doseq [[model-name joined-name] {"Products → Category" "Card 1 - Product → Category"
                                        "Products → Kind"     "Card 1 - Product → Kind"
                                        "Kind"                "Card 1 - Product → Kind"
                                        "Foo → Kind"          "Card 1 - Product → Foo → Kind"
                                        "Category"            "Card 1 - Product → Category"}]
        (testing model-name
          (let [mp       (mock-card-provider meta/metadata-provider 1 :model orders
                                             (edit-column (long-returned-columns orders) category {:display-name model-name}))
                query    (lib/query mp (lib.metadata/card mp 1))
                column   (m/find-first #(= (:id %) category) (lib/breakoutable-columns query))
                breakout (lib/breakout query column)
                joined   (lib/join (lib/query mp (meta/table-metadata :reviews))
                                   (lib/join-clause (lib.metadata/card mp 1)
                                                    [(lib/= (meta/field-metadata :reviews :product-id)
                                                            (m/find-first #(= (:name %) "PRODUCT_ID") (lib/returned-columns query)))]))]
            (is (= model-name
                   (:display-name (lib/display-info query column))))
            (is (= [model-name]
                   (map :display-name (long-returned-columns breakout))
                   (map :display-name (long-returned-columns (lib/append-stage breakout)))))
            (testing "after joining the model"
              (is (= joined-name
                     (:display-name (m/find-first #(= (:id %) category) (long-returned-columns joined))))))))))))

(deftest ^:parallel renamed-implicitly-joined-column-of-model-test
  (testing "the name that a model gives an implicitly joined column is final"
    (let [orders   (lib/query meta/metadata-provider (meta/table-metadata :orders))
          category (m/find-first #(= (:id %) (meta/id :products :category)) (lib/visible-columns orders))
          orders   (lib/with-fields orders [(meta/field-metadata :orders :id) category])]
      (doseq [model-name ["Product → Category" "Foo → Category" "Category" "Kind"]]
        (testing model-name
          (let [mp    (mock-card-provider meta/metadata-provider 1 :model orders
                                          (edit-column (long-returned-columns orders) (:id category) {:display-name model-name}))
                query (lib/query mp (lib.metadata/card mp 1))]
            (doseq [query [query (lib/append-stage query)]]
              (is (=? [{:display-name "ID"}
                       {:display-name             model-name
                        :lib/original-fk-field-id (meta/id :orders :product-id)}]
                      (lib/returned-columns query))))))))))

(deftest ^:parallel renamed-nested-column-of-model-test
  (testing "the name that a model gives a nested column is final"
    (let [mp     (lib.tu/mock-metadata-provider
                  meta/metadata-provider
                  {:fields [(assoc (meta/field-metadata :orders :quantity)
                                   :id 1, :name "child", :display-name "Child", :parent-id (meta/id :orders :total))]})
          orders (lib/query mp (meta/table-metadata :orders))
          orders (lib/with-fields orders [(m/find-first #(= (:id %) 1) (lib/fieldable-columns orders))])
          cols   (long-returned-columns orders)
          mp     (mock-card-provider mp 1 :model orders (edit-column cols 1 {:display-name "Kind"}))
          query  (lib/query mp (lib.metadata/card mp 1))]
      (is (= ["Total: Child"]
             (map :display-name cols)))
      (is (= ["Kind"]
             (map :display-name (lib/returned-columns query))
             (map #(:display-name (lib/display-info query %)) (lib/visible-columns query)))))))

(deftest ^:parallel ref-to-renamed-column-of-second-join-in-model-test
  (testing "a ref with an ID and the alias of a join in a model finds the column of that join after it is renamed"
    (let [title  (meta/id :products :title)
          join   (fn [query join-alias fk]
                   (lib/join query (-> (lib/join-clause (meta/table-metadata :products)
                                                        [(lib/= (meta/field-metadata :orders fk)
                                                                (meta/field-metadata :products :id))])
                                       (lib/with-join-alias join-alias))))
          orders (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                     (join "P1" :product-id)
                     (join "P2" :quantity))
          cols   (mapv #(cond-> %
                          (= (:id %) title) (assoc :display-name (str (:lib/original-join-alias %) " title")))
                       (long-returned-columns orders))
          mp     (mock-card-provider meta/metadata-provider 1 :model orders cols)
          query  (lib/query mp (lib.metadata/card mp 1))]
      (doseq [join-alias   ["P1" "P2"]
              [query stage] [[query 0] [(lib/append-stage query) 1]]]
        (is (=? {:display-name            (str join-alias " title")
                 :lib/source-column-alias (str join-alias "__TITLE")}
                (lib.metadata.calculation/metadata query stage [:field {:lib/uuid (str (random-uuid)), :join-alias join-alias} title])))))))

(deftest ^:parallel own-column-of-question-on-model-test
  (testing "a column that a question on a model adds doesn't get the metadata of the model's column with the same name"
    (let [orders   (lib/query meta/metadata-provider (meta/table-metadata :orders))
          counts   (-> orders
                       (lib/breakout (meta/field-metadata :orders :product-id))
                       (lib/aggregate (lib/count)))
          model    (fn [query column-name]
                     (mock-card-provider meta/metadata-provider 1 :model query
                                         (mapv #(cond-> % (= (:name %) column-name) (assoc :display-name "Edited"))
                                               (long-returned-columns query))))
          names    (fn [mp add-column]
                     (let [question (add-column (lib/query mp (lib.metadata/card mp 1)))
                           mp       (mock-card-provider mp 2 :question question (long-returned-columns question))]
                       (map :display-name (lib.card/card-returned-columns mp (lib.metadata/card mp 2)))))]
      (testing "aggregation"
        (is (= ["Count"]
               (names (model counts "count") #(lib/aggregate % (lib/count)))))
        (testing "after a column of the model with the same name"
          (is (= ["Edited" "Count"]
                 (names (model counts "count")
                        #(-> %
                             (lib/breakout (m/find-first (comp #{"count"} :name) (lib/breakoutable-columns %)))
                             (lib/aggregate (lib/count))))))))
      (testing "expression"
        (is (= ["ID" "TOTAL"]
               (names (model orders "TOTAL")
                      #(let [query (lib/expression % "TOTAL" (lib/+ 1 1))]
                         (lib/with-fields query [(m/find-first (comp #{"ID"} :name) (lib/fieldable-columns query))
                                                 (lib/expression-ref query "TOTAL")]))))))
      (testing "column of a join with the same alias as a join in the model"
        (is (= "Products → Category"
               (last (names (model (orders-with-products orders) "CATEGORY")
                            #(let [query (orders-with-products (lib/with-fields % [(m/find-first (comp #{"PRODUCT_ID"} :name)
                                                                                                 (lib/fieldable-columns %))]))]
                               (lib/breakout query (m/find-first (fn [col]
                                                                   (and (= (:id col) (meta/id :products :category))
                                                                        (= (:lib/source col) :source/joins)))
                                                                 (lib/breakoutable-columns query))))))))))))

(deftest ^:parallel question-that-uses-model-indirectly-test
  (testing "the columns of a question have the edits of a model that it uses through another question or in a join"
    (let [orders     (lib/query meta/metadata-provider (meta/table-metadata :orders))
          old-cols   (long-returned-columns orders)
          mp         (mock-card-provider meta/metadata-provider 1 :model orders
                                         (mapv #(cond-> % (= (:name %) "SUBTOTAL") (assoc :display-name "Net")) old-cols))
          on-card    (fn [mp card-id] (lib/query mp (lib.metadata/card mp card-id)))
          mp         (mock-card-provider mp 2 :question (on-card mp 1) old-cols)
          mp         (mock-card-provider mp 3 :question (on-card mp 2) old-cols)
          joined     (lib/join (lib/query mp (meta/table-metadata :orders))
                               (-> (lib/join-clause (lib.metadata/card mp 1)
                                                    [(lib/= (meta/field-metadata :orders :id)
                                                            (m/find-first (comp #{"ID"} :name) old-cols))])
                                   (lib/with-join-alias "M")
                                   (lib/with-join-fields :all)))
          mp         (mock-card-provider mp 4 :question joined
                                         (mapv #(cond-> % (= (:display-name %) "M → Net") (assoc :display-name "M → Subtotal"))
                                               (long-returned-columns joined)))
          names      (fn [card-id]
                       (into #{} (map :display-name) (lib.card/card-returned-columns mp (lib.metadata/card mp card-id))))]
      (is (contains? (names 3) "Net"))
      (is (contains? (names 4) "M → Net")))))

(deftest ^:parallel question-on-model-with-copied-field-test
  (testing "a question on a model keeps the Field ID that running it found for an expression that is only a field"
    (let [orders   (lib/query meta/metadata-provider (meta/table-metadata :orders))
          query    (lib/expression orders "Net" (meta/field-metadata :orders :subtotal))
          net      (comp #{"Net"} :name)
          with-id  (fn [cols id] (mapv #(cond-> % (net %) (assoc :id id)) cols))
          mp       (mock-card-provider meta/metadata-provider 1 :model query (with-id (long-returned-columns query) nil))
          question (lib/query mp (lib.metadata/card mp 1))
          mp       (mock-card-provider mp 2 :question question
                                       (with-id (long-returned-columns question) (meta/id :orders :subtotal)))]
      (is (= (meta/id :orders :subtotal)
             (:id (m/find-first net (lib.card/card-returned-columns mp (lib.metadata/card mp 2)))))))))

(deftest ^:parallel question-on-model-with-unknown-metadata-test
  (testing "a question on a model has its saved columns if the metadata provider doesn't have all that its query uses"
    (let [orders  (lib/query meta/metadata-provider (meta/table-metadata :orders))
          mp      (-> meta/metadata-provider
                      (mock-card-provider 1 :model orders (long-returned-columns orders))
                      (lib.tu/mock-metadata-provider
                       {:cards    [{:id            3
                                    :name          "Orders question"
                                    :type          :question
                                    :database-id   (meta/id)
                                    :dataset-query orders}
                                   {:id            4
                                    :name          "Revenue"
                                    :type          :metric
                                    :database-id   (meta/id)
                                    :dataset-query (lib/aggregate orders (lib/sum (meta/field-metadata :orders :total)))}]
                        :measures [{:id         5
                                    :name       "Income"
                                    :table-id   (meta/id :orders)
                                    :definition (lib/aggregate orders (lib/sum (meta/field-metadata :orders :total)))}]
                        :segments [{:id         6
                                    :name       "Large"
                                    :table-id   (meta/id :orders)
                                    :definition (lib/filter orders (lib/> (meta/field-metadata :orders :total) 100))}]}))
          model   (lib/query mp (lib.metadata/card mp 1))
          columns (fn [question]
                    (let [saved (mapv #(assoc % :display-name (str "Saved " (:display-name %))) (long-returned-columns question))
                          mp    (mock-card-provider
                                 (lib.tu/mock-metadata-provider
                                  {:database meta/database
                                   :tables   [(meta/table-metadata :orders)]
                                   :fields   (cons (meta/field-metadata :products :id)
                                                   (map #(meta/field-metadata :orders %) (meta/fields :orders)))
                                   :cards    [(lib.metadata/card mp 1)]})
                                 2 :question question saved)]
                      ;; unlike in production, an unknown table or field throws where schemas are enforced
                      (mu/disable-enforcement
                        (mapv :display-name (lib.card/card-returned-columns mp (lib.metadata/card mp 2))))))
          clause  (fn [clause-type id]
                    [clause-type {:lib/uuid (str (random-uuid))} id])]
      (testing "nothing is unknown"
        (is (= ["Count"] (columns (lib/aggregate model (lib/count))))))
      (testing "explicit join with a table"
        (is (some #{"Saved Products → Category"} (columns (orders-with-products model)))))
      (testing "explicit join with a card"
        (is (some #{"Saved Other → Total"}
                  (columns (lib/join model (-> (lib/join-clause (lib.metadata/card mp 3)
                                                                [(lib/= (meta/field-metadata :orders :id)
                                                                        (meta/field-metadata :orders :id))])
                                               (lib/with-join-alias "Other")))))))
      (testing "implicit join"
        (is (= ["Saved Product → Category" "Saved Count"]
               (columns (-> model
                            (lib/aggregate (lib/count))
                            (lib/breakout (m/find-first #(= (:id %) (meta/id :products :category))
                                                        (lib/breakoutable-columns model))))))))
      (testing "metric"
        (is (= ["Saved Revenue"] (columns (lib/aggregate model (clause :metric 4))))))
      (testing "measure"
        (is (= ["Saved Income"] (columns (lib/aggregate model (clause :measure 5))))))
      (testing "segment"
        (is (= ["Saved Count"] (columns (-> model (lib/aggregate (lib/count)) (lib/filter (clause :segment 6))))))))))

(deftest ^:parallel question-on-model-with-broken-query-test
  (testing "a question on a model has its saved columns if its query uses an expression that is gone"
    ;; the schema of a query refuses such a ref, but schemas are not enforced in production
    (mu/disable-enforcement
      (let [orders   (lib/query meta/metadata-provider (meta/table-metadata :orders))
            mp       (mock-card-provider meta/metadata-provider 1 :model orders (long-returned-columns orders))
            question (lib/expression (lib/query mp (lib.metadata/card mp 1)) "Double" (lib/+ 1 1))
            broken   (-> (lib/aggregate question (lib/sum (lib/expression-ref question "Double")))
                         (m/dissoc-in [:stages 0 :expressions]))
            mp       (mock-card-provider mp 2 :question broken [{:lib/type     :metadata/column
                                                                 :name         "sum"
                                                                 :display-name "Saved sum"
                                                                 :base-type    :type/Integer}])]
        (is (= ["Saved sum"]
               (map :display-name (lib/returned-columns (lib/query mp (lib.metadata/card mp 2))))))))))

(deftest ^:parallel measured-types-of-question-on-model-test
  (let [people (lib/query meta/metadata-provider (meta/table-metadata :people))
        mp     (mock-card-provider meta/metadata-provider 1 :model people (long-returned-columns people))
        model  (lib/query mp (lib.metadata/card mp 1))
        types  (fn [mp column saved]
                 (let [question (lib/expression model "X" column)
                       cols     (mapv #(cond-> % (= (:name %) "X") (merge saved)) (long-returned-columns question))
                       mp       (mock-card-provider mp 2 :question question cols)]
                   (->> (lib/returned-columns (lib/query mp (lib.metadata/card mp 2)))
                        (m/find-first #(= (:name %) "X"))
                        ((juxt :base-type :effective-type)))))
        date   (lib/datetime-add (m/find-first #(= (:name %) "BIRTH_DATE") (lib/visible-columns model)) 9 :hour)]
    (testing "a column has the type that a run measured, e.g. a date plus some hours is a datetime"
      (is (= [:type/DateTime :type/DateTime]
             (types mp date {:base-type :type/DateTime, :effective-type :type/DateTime}))))
    (testing "a saved type of another kind is old"
      (is (= [:type/Date :type/Date]
             (types mp date {:base-type :type/Text, :effective-type :type/Text}))))
    (testing "an unknown saved type is not used"
      (is (= [:type/Date :type/Date]
             (types mp date {:base-type :type/*, :effective-type :type/*}))))
    (testing "a saved date is old if the column has a time now, so a filter by day must not compare it with a date"
      (is (= [:type/DateTimeWithLocalTZ :type/DateTimeWithLocalTZ]
             (types mp (m/find-first #(= (:name %) "CREATED_AT") (lib/visible-columns model))
                    {:base-type :type/Date, :effective-type :type/Date, :id nil}))))))

(deftest ^:parallel measured-type-of-field-with-unknown-type-test
  (testing "a run can measure the type of a field whose type is unknown"
    (let [mp     (lib.tu/merged-mock-metadata-provider
                  meta/metadata-provider
                  {:fields [{:id (meta/id :orders :quantity), :base-type :type/*, :effective-type :type/*}]})
          orders (lib/query mp (lib.metadata/table mp (meta/id :orders)))
          mp     (mock-card-provider mp 1 :model orders (long-returned-columns orders))
          model  (lib/query mp (lib.metadata/card mp 1))
          mp     (mock-card-provider mp 2 :question model
                                     (edit-column (long-returned-columns model) (meta/id :orders :quantity)
                                                  {:base-type :type/Integer, :effective-type :type/Integer}))]
      (is (=? {:base-type :type/Integer, :effective-type :type/Integer}
              (m/find-first #(= (:name %) "QUANTITY")
                            (lib/returned-columns (lib/query mp (lib.metadata/card mp 2)))))))))

(deftest ^:parallel measured-types-of-coerced-field-test
  (testing "the effective type of a question's column follows the current coercion of its field"
    (let [effective-type (fn [before after]
                           (let [with-coercion (fn [coercion]
                                                 (lib.tu/merged-mock-metadata-provider
                                                  meta/metadata-provider
                                                  {:fields [(merge {:id (meta/id :orders :quantity)} coercion)]}))
                                 orders        (fn [mp]
                                                 (lib/query mp (lib.metadata/table mp (meta/id :orders))))
                                 with-cards    (fn [mp saved]
                                                 (let [mp (mock-card-provider mp 1 :model (orders mp) (long-returned-columns (orders mp)))]
                                                   (mock-card-provider mp 2 :question (lib/query mp (lib.metadata/card mp 1)) saved)))
                                 saved         (long-returned-columns (orders (with-coercion before)))
                                 mp            (with-cards (with-coercion after) saved)]
                             (->> (lib/returned-columns (lib/query mp (lib.metadata/card mp 2)))
                                  (m/find-first #(= (:name %) "QUANTITY"))
                                  :effective-type)))
          seconds        {:coercion-strategy :Coercion/UNIXSeconds->DateTime, :effective-type :type/Instant}
          none           {:coercion-strategy nil, :effective-type :type/Integer}]
      (is (= :type/Instant (effective-type none seconds)))
      (is (= :type/Integer (effective-type seconds none)))
      (is (= :type/Date (effective-type {:coercion-strategy :Coercion/ISO8601->DateTime, :effective-type :type/DateTime}
                                        {:coercion-strategy :Coercion/ISO8601->Date, :effective-type :type/Date}))))))

(deftest ^:parallel saved-columns-of-other-fields-test
  (testing "a column doesn't get the metadata of a column that had its name before"
    (let [orders (lib/query meta/metadata-provider (meta/table-metadata :orders))
          cols   (mapv #(cond-> %
                          (= (:name %) "TOTAL") (assoc :id (meta/id :orders :tax), :display-name "Old tax"))
                       (long-returned-columns orders))
          mp     (mock-card-provider meta/metadata-provider 1 :model orders cols)]
      (is (= "Total"
             (->> (lib.card/add-card-metadata (lib.metadata/card mp 1) cols (long-returned-columns orders))
                  (m/find-first #(= (:id %) (meta/id :orders :total)))
                  :display-name))))))

(deftest ^:parallel same-column-in-card-metadata-test
  (let [column (fn [column-name & {:as options}]
                 (merge {:lib/type :metadata/column, :name column-name, :base-type :type/Integer} options))
        model  {:lib/type :metadata/card, :id 1, :name "Card 1", :type :model, :database-id (meta/id)}
        names  (fn [card-cols cols]
                 (let [on-model (map :display-name (lib.card/add-card-metadata model card-cols cols))]
                   (testing "the results of the model have the same names"
                     (is (= on-model
                            (map :display-name (lib.card/merge-model-metadata cols card-cols false)))))
                   on-model))
        joined (column "ID" :lib/desired-column-alias "Products__ID", :lib/deduplicated-name "ID_2")]
    (testing "metadata with aliases"
      (is (= ["Saved"]
             (names [(column "ID" :lib/source-column-alias "Products__ID", :display-name "Saved")] [joined]))))
    (testing "metadata without aliases, for columns with one ID"
      (is (= ["Month" "Year"]
             (names [(column "CREATED_AT" :id 5, :display-name "Month")
                     (column "CREATED_AT_2" :id 5, :display-name "Year")]
                    [(column "CREATED_AT" :id 5)
                     (column "CREATED_AT" :id 5, :lib/desired-column-alias "Orders__CREATED_AT", :lib/deduplicated-name "CREATED_AT_2")]))))
    (testing "very old metadata, with a name that the column doesn't have anymore"
      (is (= ["Saved"]
             (names [(column "ID_3" :id 5, :display-name "Saved")] [(assoc joined :id 5)]))))
    (testing "very old metadata, for a joined column without an ID"
      (is (= [nil "Saved"]
             (names [(column "ID_2" :display-name "Saved")] [(column "ID") joined]))))
    (testing "a column without an ID that the metadata doesn't have"
      (is (= [nil]
             (names [(column "A" :display-name "Other")] [(column "B")])))
      (testing "and whose name is the alias of another column"
        (is (= [nil "Saved"]
               (names [(column "A" :lib/source-column-alias "A", :display-name "Saved")]
                      [(column "A" :lib/desired-column-alias "J__A", :lib/deduplicated-name "A")
                       (column "A" :lib/desired-column-alias "A", :lib/deduplicated-name "A_2")])))))))

(deftest ^:parallel add-card-metadata-without-value-test
  (testing "a value that a model does not have is kept"
    (let [col {:lib/type :metadata/column, :name "USER_ID", :base-type :type/Integer, :fk-target-field-id 7}]
      (is (=? [{:semantic-type :type/Category, :fk-target-field-id 7}]
              (lib.card/add-card-metadata {:lib/type :metadata/card, :id 1, :name "Card 1", :type :model, :database-id (meta/id)}
                                          [(assoc col :semantic-type :type/Category, :fk-target-field-id nil)]
                                          [col]))))))

(deftest ^:parallel add-card-metadata-types-test
  (let [card  {:lib/type :metadata/card, :id 1, :name "Card 1", :type :question, :database-id (meta/id)}
        types (fn [col]
                (->> (lib.card/add-card-metadata card
                                                 [{:lib/type       :metadata/column
                                                   :name           "X"
                                                   :base-type      :type/BigInteger
                                                   :effective-type :type/BigInteger}]
                                                 [(merge {:lib/type :metadata/column, :name "X"} col)])
                     first
                     ((juxt :base-type :effective-type))))]
    (testing "the effective type of a column tells whether the measured type fits, e.g. for the month of the year"
      (is (= [:type/BigInteger :type/BigInteger]
             (types {:base-type :type/DateTime, :effective-type :type/Integer}))))
    (testing "the base type does it if there is no effective type"
      (is (= [:type/BigInteger :type/BigInteger]
             (types {:base-type :type/Integer}))))))

(deftest ^:parallel question-with-empty-query-test
  (testing "a question with an empty query has its saved columns"
    (let [mp (mock-card-provider meta/metadata-provider 1 :question {} [(meta/field-metadata :orders :id)])]
      (is (= ["ID"]
             (map :display-name (lib.card/card-returned-columns mp (lib.metadata/card mp 1))))))))

(deftest ^:parallel names-in-pickers-test
  (let [orders (lib/query meta/metadata-provider (meta/table-metadata :orders))]
    (testing "a unit that is picked replaces the name of the unit of a question's column"
      (let [query (lib/breakout orders (lib/with-temporal-bucket (meta/field-metadata :orders :created-at) :month))
            mp    (mock-card-provider meta/metadata-provider 1 :question query (long-returned-columns query))
            query (lib/query mp (lib.metadata/card mp 1))
            col   (first (lib/breakoutable-columns query))]
        (is (= "Created At: Month"
               (:display-name (lib/display-info query col))))
        (is (= "Created At: Year"
               (:display-name (lib/display-info query (lib/with-temporal-bucket col :year)))))))
    (testing "the name of a join is not added to a name that starts with it"
      (let [total  (meta/id :orders :total)
            mp     (mock-card-provider meta/metadata-provider 1 :model orders
                                       (edit-column (long-returned-columns orders) total {:display-name "M → Total"}))
            query  (lib/join (lib/query mp (meta/table-metadata :reviews))
                             (-> (lib/join-clause (lib.metadata/card mp 1)
                                                  [(lib/= (meta/field-metadata :reviews :rating)
                                                          (meta/field-metadata :orders :id))])
                                 (lib/with-join-alias "M")))]
        (is (= "M → Total"
               (:long-display-name (lib/display-info query (m/find-first #(= (:id %) total) (lib/visible-columns query))))))))))

(deftest ^:parallel named-ref-with-unit-in-next-stage-test
  (testing "the next stage has the whole name of a column whose ref has a name and a unit"
    (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                    (lib/breakout (-> (lib/ref (meta/field-metadata :orders :created-at))
                                      (lib/with-temporal-bucket :month)
                                      (lib.options/update-options assoc :display-name "Placed"))))]
      (is (= ["Placed: Month"]
             (map :display-name (long-returned-columns query))
             (let [query (lib/append-stage query)]
               (map #(:display-name (lib/display-info query %)) (lib/breakoutable-columns query))))))))

(deftest ^:parallel joined-column-with-join-separator-in-its-name-test
  (testing "an arrow in the name of a column is not the name of a join"
    (let [mp    (lib.tu/merged-mock-metadata-provider
                 meta/metadata-provider
                 {:fields [{:id (meta/id :products :price), :display-name "Price (USD → EUR)"}]})
          query (orders-with-products (lib/query mp (meta/table-metadata :orders)))
          price (fn [cols]
                  (:display-name (m/find-first #(= (:id %) (meta/id :products :price)) cols)))]
      (is (= "Products → Price (USD → EUR)"
             (price (long-returned-columns query))
             (price (lib/returned-columns (lib/append-stage query))))))))

(deftest ^:parallel saved-coercion-that-field-does-not-have-test
  (testing "a card and a question on it have the current type of a field, also if its coercion changed after the card was saved"
    (let [with-coercion (fn [coercion effective-type]
                          (lib.tu/merged-mock-metadata-provider
                           meta/metadata-provider
                           {:fields [{:id                (meta/id :orders :quantity)
                                      :coercion-strategy coercion
                                      :effective-type    effective-type}]}))
          orders        (fn [mp]
                          (lib/query mp (lib.metadata/table mp (meta/id :orders))))
          saved         (long-returned-columns (orders (with-coercion :Coercion/UNIXSeconds->DateTime :type/Instant)))]
      (doseq [card-type                 [:question :model]
              [coercion effective-type] [[:Coercion/UNIXSeconds->DateTime :type/Instant]
                                         [:Coercion/UNIXMilliSeconds->DateTime :type/DateTime]
                                         [nil :type/Integer]]]
        (testing [card-type coercion]
          (let [mp (with-coercion coercion effective-type)
                mp (mock-card-provider mp 1 card-type (orders mp) saved)
                mp (mock-card-provider mp 2 :question (lib/query mp (lib.metadata/card mp 1)) saved)]
            (doseq [card-id [1 2]]
              (is (= effective-type
                     (->> (lib/returned-columns (lib/query mp (lib.metadata/card mp card-id)))
                          (m/find-first #(= (:name %) "QUANTITY"))
                          :effective-type))))))))))

(deftest ^:parallel renamed-bucketed-column-of-model-test
  (testing "the name that a model gives a bucketed or binned column is final"
    (let [orders (lib/query meta/metadata-provider (meta/table-metadata :orders))
          total  (meta/field-metadata :orders :total)]
      (doseq [[column bucket-name] [[(lib/with-temporal-bucket (meta/field-metadata :orders :created-at) :month) "Month"]
                                    [(lib/with-binning total (m/find-first #(= (:display-name %) "10 bins")
                                                                           (lib/available-binning-strategies orders total)))
                                     "10 bins"]]
              :let                 [original-name (:display-name (meta/field-metadata :orders (if (= bucket-name "Month") :created-at :total)))
                                    query         (lib/breakout orders column)]
              model-name           [(str original-name ": " bucket-name)
                                    (str original-name ": final")
                                    original-name
                                    "Amount"]]
        (testing model-name
          (let [mp    (mock-card-provider meta/metadata-provider 1 :model query
                                          (edit-column (long-returned-columns query) (:id column) {:display-name model-name}))
                query (lib/query mp (lib.metadata/card mp 1))]
            (is (= [model-name]
                   (map #(:display-name (lib/display-info query %)) (lib/breakoutable-columns query))))
            (testing "another unit or binning replaces the name of this one, if there is one"
              (let [col            (first (lib/breakoutable-columns query))
                    [col' new-end] (if (= bucket-name "Month")
                                     [(lib/with-temporal-bucket col :year) "Year"]
                                     [(lib/with-binning col {:strategy :num-bins, :num-bins 50}) "50 bins"])
                    rebucketed     (lib/breakout query col')
                    base-name      (cond-> model-name
                                     (str/ends-with? model-name (str ": " bucket-name))
                                     (subs 0 (- (count model-name) (count ": ") (count bucket-name))))]
                (is (= [(str base-name ": " new-end)]
                       (map :display-name (lib/returned-columns rebucketed))
                       (map :display-name (lib/returned-columns (lib/append-stage rebucketed)))))))))))))

(deftest ^:parallel model-column-visibility-test
  (testing "the visibility that a model gives a column is final, unless queries must not offer the column"
    (let [orders (lib/query meta/metadata-provider (meta/table-metadata :orders))
          total  (meta/id :orders :total)]
      (doseq [[field-visibility model-visibility expected] [[:normal :details-only :details-only]
                                                            [:normal :normal :normal]
                                                            [:details-only :normal :normal]
                                                            [:hidden :details-only :details-only]
                                                            [:sensitive :normal :sensitive]
                                                            [:sensitive :details-only :sensitive]
                                                            [:retired :normal :retired]]]
        (testing [field-visibility model-visibility]
          (let [mp (-> (lib.tu/merged-mock-metadata-provider
                        meta/metadata-provider
                        {:fields [{:id total, :visibility-type field-visibility}]})
                       (mock-card-provider 1 :model orders
                                           (edit-column (lib/returned-columns orders) total {:visibility-type model-visibility})))]
            (is (=? {:visibility-type expected}
                    (m/find-first #(= (:id %) total)
                                  (lib.card/card-returned-columns mp (lib.metadata/card mp 1)))))))))))

(deftest ^:parallel question-column-visibility-test
  (testing "a column of a question has the current visibility of its field"
    (let [orders (lib/query meta/metadata-provider (meta/table-metadata :orders))
          total  (meta/id :orders :total)
          mp     (-> (lib.tu/merged-mock-metadata-provider
                      meta/metadata-provider
                      {:fields [{:id total, :visibility-type :details-only}]})
                     (mock-card-provider 1 :question orders
                                         (edit-column (lib/returned-columns orders) total {:visibility-type :normal})))]
      (is (=? {:visibility-type :details-only}
              (m/find-first #(= (:id %) total)
                            (lib.card/card-returned-columns mp (lib.metadata/card mp 1))))))))

(deftest ^:parallel fallback-display-name-test
  (is (= "Question 42" (lib.card/fallback-display-name 42)))
  (is (= "Question 7" (lib.card/fallback-display-name 7))))

(deftest ^:parallel saved-question-metadata-test
  (let [card (:venues (lib.tu/mock-cards))
        mp (lib.tu/mock-metadata-provider
            meta/metadata-provider
            {:cards [card]})]
    (testing "returns same results as card-returned-columns"
      (is (= (lib.card/card-returned-columns mp card)
             (lib.card/saved-question-metadata mp (:id card)))))
    (testing "returns nil for a nonexistent card"
      (is (nil? (lib.card/saved-question-metadata mp 99999))))))
