(ns metabase.query-processor.inline-references-test
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.collections.models.collection :as collection]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor :as qp]
   [metabase.query-processor.inline-references :as qp.inline-references]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.test :as mt]))

(defn- remaining-references [query]
  (into {}
        (remove (comp empty? val))
        (dissoc (lib/all-referenced-entity-ids [query]) :table)))

(defn- rows [query]
  (mt/rows (qp/process-query query)))

(defn- column-names [query]
  (map :name (mt/cols (qp/process-query query))))

(defn- without-referenced-entities [query]
  (lib/query (mt/metadata-provider) query))

(defn- references-in-sql? [query]
  (boolean (re-find #"\{\{\s*(snippet:|#)" (pr-str (dissoc query :lib/metadata)))))

(defn- check-inlines [query]
  (let [inlined (qp.inline-references/inline-references query)]
    (is (= {} (remaining-references inlined)))
    (is (not (references-in-sql? inlined)))
    (is (seq (rows query)))
    (is (= (column-names query) (column-names (without-referenced-entities inlined))))
    (is (= (rows query) (rows (without-referenced-entities inlined))))
    inlined))

(defn- card [id card-type query]
  {:id id, :name (str "Card " id), :type card-type, :database-id (mt/id), :dataset-query (dissoc query :lib/metadata)})

(defn- native-card [id card-type sql & [mp]]
  (let [query (lib/native-query (or mp (mt/metadata-provider)) sql)]
    (assoc (card id card-type query)
           :result-metadata (-> (qp/process-query query) :data :results_metadata :columns))))

(defn- with-tag [query tag-name changes]
  (lib/with-template-tags query (mapv #(cond-> % (= tag-name (:name %)) (merge changes))
                                      (lib/template-tags query))))

(defn- table [mp table-name]
  (lib/query mp (lib.metadata/table mp (mt/id table-name))))

(defn- field [mp table-name field-name]
  (lib.metadata/field mp (mt/id table-name field-name)))

(defn- column [query column-name]
  (m/find-first #(= column-name (:name %)) (lib/visible-columns query)))

(defn- venues-at-price-4 [mp]
  (lib/filter (table mp :venues) (lib/= (field mp :venues :price) 4)))

(defn- sum-of-price [mp]
  (lib/aggregate (table mp :venues) (lib/sum (field mp :venues :price))))

(defn- by-category [query mp]
  (lib/breakout query (field mp :venues :category_id)))

(defn- joined-with-card [mp card-id]
  (let [venues   (table mp :venues)
        category (field mp :venues :category_id)
        card     (lib.metadata/card mp card-id)
        id       (m/find-first #(= "ID" (:name %)) (lib/join-condition-rhs-columns venues card (lib/ref category) nil))]
    (-> venues
        (lib/join (lib/join-clause card [(lib/= category id)]))
        (lib/order-by (field mp :venues :id)))))

(defn- categories-below-10 [mp]
  (lib/filter (table mp :categories) (lib/< (field mp :categories :id) 10)))

(defn- segment [mp]
  {:id 1, :name "Price 4", :table-id (mt/id :venues), :definition (venues-at-price-4 mp)})

(defn- measure [mp]
  {:id 1, :name "Sum of price", :table-id (mt/id :venues), :definition (sum-of-price mp)})

(deftest ^:parallel source-card-test
  (let [mp (lib.tu/mock-metadata-provider (mt/metadata-provider)
                                          {:cards [(card 1 :question (venues-at-price-4 (mt/metadata-provider)))]})]
    (check-inlines (lib/query mp (lib.metadata/card mp 1)))))

(deftest ^:parallel model-test
  (let [mp (lib.tu/mock-metadata-provider (mt/metadata-provider)
                                          {:cards [(card 1 :model (venues-at-price-4 (mt/metadata-provider)))]})]
    (check-inlines (lib/query mp (lib.metadata/card mp 1)))))

(deftest ^:parallel native-model-test
  (let [mp (lib.tu/mock-metadata-provider (mt/metadata-provider)
                                          {:cards [(native-card 1 :model "SELECT * FROM VENUES WHERE PRICE = 4")]})]
    (check-inlines (lib/query mp (lib.metadata/card mp 1)))))

(deftest ^:parallel join-against-card-test
  (let [mp (lib.tu/mock-metadata-provider (mt/metadata-provider)
                                          {:cards [(card 1 :question (categories-below-10 (mt/metadata-provider)))]})]
    (check-inlines (joined-with-card mp 1))))

(deftest ^:parallel metric-test
  (let [metric (card 1 :metric (lib/aggregate (venues-at-price-4 (mt/metadata-provider)) (lib/count)))
        mp     (lib.tu/mock-metadata-provider (mt/metadata-provider) {:cards [metric]})]
    (check-inlines (-> (table mp :venues)
                       (lib/aggregate (lib.metadata/metric mp 1))
                       (by-category mp)))))

(deftest ^:parallel measure-test
  (let [mp (lib.tu/mock-metadata-provider (mt/metadata-provider) {:measures [(measure (mt/metadata-provider))]})]
    (check-inlines (-> (table mp :venues)
                       (lib/aggregate (lib.metadata/measure mp 1))
                       (by-category mp)))))

(deftest ^:parallel segment-test
  (let [mp (lib.tu/mock-metadata-provider (mt/metadata-provider) {:segments [(segment (mt/metadata-provider))]})]
    (check-inlines (lib/filter (table mp :venues) (lib.metadata/segment mp 1)))))

(deftest ^:parallel nested-test
  (testing "a card on a model that uses a segment, and a query using that segment and a measure"
    (let [mp       (lib.tu/mock-metadata-provider (mt/metadata-provider)
                                                  {:segments [(segment (mt/metadata-provider))]
                                                   :measures [(measure (mt/metadata-provider))]})
          mp       (lib.tu/mock-metadata-provider
                    mp {:cards [(card 1 :model (lib/filter (table mp :venues) (lib.metadata/segment mp 1)))]})
          on-model (lib/query mp (lib.metadata/card mp 1))
          mp       (lib.tu/mock-metadata-provider
                    mp {:cards [(card 2 :question (-> on-model
                                                      (lib/aggregate (lib/count))
                                                      (lib/breakout (column on-model "CATEGORY_ID"))))]})]
      (check-inlines (lib/query mp (lib.metadata/card mp 2)))
      (check-inlines (-> (table mp :venues)
                         (lib/filter (lib.metadata/segment mp 1))
                         (lib/aggregate (lib.metadata/measure mp 1))
                         (by-category mp)))))
  (testing "a join against a card whose source is a native card"
    (let [mp (lib.tu/mock-metadata-provider
              (mt/metadata-provider) {:cards [(native-card 1 :question "SELECT * FROM CATEGORIES WHERE ID < 10")]})
          mp (lib.tu/mock-metadata-provider mp {:cards [(card 2 :question (lib/query mp (lib.metadata/card mp 1)))]})]
      (check-inlines (joined-with-card mp 2)))))

(deftest ^:parallel already-inlined-test
  (testing "an MBQL query on a table"
    (check-inlines (lib/order-by (venues-at-price-4 (mt/metadata-provider)) (field (mt/metadata-provider) :venues :id))))
  (testing "a native query with no snippet or card tags is unchanged"
    (let [query    (-> (lib/native-query (mt/metadata-provider) "SELECT * FROM VENUES WHERE PRICE = {{price}}")
                       (with-tag "price" {:type :number, :default "4"}))
          inlined (qp.inline-references/inline-references query)]
      (is (= ((juxt lib/raw-native-query lib/template-tags) query)
             ((juxt lib/raw-native-query lib/template-tags) inlined)))
      (is (= {} (remaining-references inlined)))
      (is (= (rows query) (rows inlined))))))

(defn- inline-failure [query]
  (try
    (qp.inline-references/inline-references query)
    nil
    (catch clojure.lang.ExceptionInfo e
      {:message (ex-message e), :data (ex-data e)})))

(deftest ^:parallel missing-reference-test
  (let [base      (mt/metadata-provider)
        all-mp    (lib.tu/mock-metadata-provider base {:cards    [(card 1 :question (categories-below-10 base))]
                                                       :segments [(segment base)]
                                                       :measures [(measure base)]})
        card-2    (card 2 :question (lib/query all-mp (lib.metadata/card all-mp 1)))
        on-card-2 (lib.tu/mock-metadata-provider all-mp {:cards [card-2]})]
    (doseq [[reference query]
            [[{:kind :card, :id 1}    (lib/query all-mp (lib.metadata/card all-mp 1))]
             [{:kind :card, :id 1}    (joined-with-card all-mp 1)]
             [{:kind :metric, :id 1}  (let [mp (lib.tu/mock-metadata-provider
                                                base {:cards [(card 1 :metric (lib/aggregate (venues-at-price-4 base) (lib/count)))]})]
                                        (lib/aggregate (table mp :venues) (lib.metadata/metric mp 1)))]
             [{:kind :measure, :id 1} (lib/aggregate (table all-mp :venues) (lib.metadata/measure all-mp 1))]
             [{:kind :segment, :id 1} (lib/filter (table all-mp :venues) (lib.metadata/segment all-mp 1))]]]
      (testing (str "a query reading " (name (:kind reference)) " " (:id reference) ", which has been deleted")
        (is (=? {:message (re-pattern (str "(?i).*" (name (:kind reference)) " 1.*"))
                 :data    {:type :invalid-query, :reason :missing-reference, :reference reference}}
                (inline-failure (without-referenced-entities query))))))
    (testing "a card on a card that has been deleted"
      (is (=? {:message #"(?i).*card 1.*"
               :data    {:type :invalid-query, :reason :missing-reference, :reference {:kind :card, :id 1}}}
              (inline-failure (lib/query (lib.tu/mock-metadata-provider base {:cards [card-2]})
                                         (lib/query on-card-2 (lib.metadata/card on-card-2 2)))))))))

(deftest ^:parallel invalid-mbql-test
  (testing "a client error from inlining an MBQL stage keeps its type and message"
    (let [base (mt/metadata-provider)
          mp   (lib.tu/mock-metadata-provider base {:measures [{:id 1, :name "No aggregation", :table-id (mt/id :venues)
                                                                :definition (table base :venues)}]})]
      (is (=? {:message #"(?i).*measure 1.*no aggregation.*"
               :data    {:type :invalid-measure, :reason :invalid-mbql}}
              (inline-failure (lib/aggregate (table mp :venues) (lib.metadata/measure mp 1))))))))

(defn- snippet [mp id snippet-name content]
  {:id id, :name snippet-name, :content content, :template-tags (lib/template-tags (lib/native-query mp content))})

(defn- with-snippets [mp & snippets]
  (reduce (fn [mp [id snippet-name content]]
            (lib.tu/mock-metadata-provider mp {:native-query-snippets [(snippet mp id snippet-name content)]}))
          mp
          snippets))

(defn- with-parameters [query parameters]
  (cond-> query (seq parameters) (assoc :parameters parameters)))

(defn- check-inlines-native [query & parameter-sets]
  (let [inlined (qp.inline-references/inline-references query)]
    (is (references-in-sql? query))
    (is (= {} (remaining-references inlined)))
    (is (not (references-in-sql? inlined)))
    (doseq [parameters (or parameter-sets [nil])]
      (testing (str "with parameters " (pr-str parameters))
        (is (seq (rows (with-parameters query parameters))))
        (is (= (rows (with-parameters query parameters))
               (rows (with-parameters (without-referenced-entities inlined) parameters))))))
    inlined))

(deftest ^:parallel snippet-test
  (let [mp (with-snippets (mt/metadata-provider) [1 "cheap" "PRICE = 1"])]
    (check-inlines-native (lib/native-query mp "SELECT * FROM VENUES WHERE {{snippet: cheap}} ORDER BY ID"))))

(deftest ^:parallel snippet-in-snippet-test
  (let [mp (with-snippets (mt/metadata-provider)
             [1 "cheap" "PRICE = 1"]
             [2 "cheap venues" "SELECT * FROM VENUES WHERE {{snippet: cheap}}"])]
    (check-inlines-native (lib/native-query mp "{{snippet: cheap venues}} ORDER BY ID"))))

(defn- with-cards [mp & cards]
  (reduce (fn [mp card-fn]
            (lib.tu/mock-metadata-provider mp {:cards [(card-fn mp)]}))
          mp
          cards))

(deftest ^:parallel card-tag-test
  (testing "to a native card"
    (let [mp (with-cards (mt/metadata-provider) #(native-card 1 :question "SELECT * FROM VENUES WHERE PRICE = 1" %))]
      (check-inlines-native (lib/native-query mp "SELECT * FROM {{#1}} AS v ORDER BY ID"))))
  (testing "to a native card that uses a snippet"
    (let [mp (-> (with-snippets (mt/metadata-provider) [1 "cheap" "PRICE = 1"])
                 (with-cards #(native-card 1 :question "SELECT * FROM VENUES WHERE {{snippet: cheap}}" %)))]
      (check-inlines-native (lib/native-query mp "SELECT * FROM {{#1}} AS v ORDER BY ID"))))
  (testing "to a native card, whose own tags take their defaults"
    (let [mp (with-cards (mt/metadata-provider)
               #(card 1 :question (-> (lib/native-query % (str "SELECT * FROM VENUES WHERE NAME = {{venue}}"
                                                               " [[OR PRICE = {{price}}]]"))
                                      (with-tag "venue" {:type :text, :default "Red Medicine"}))))]
      (check-inlines-native (lib/native-query mp "SELECT * FROM {{#1}} AS v ORDER BY ID"))))
  (testing "to an MBQL card"
    (let [mp (with-cards (mt/metadata-provider) #(card 1 :question (venues-at-price-4 %)))]
      (check-inlines-native (lib/native-query mp "SELECT * FROM {{#1}} AS v ORDER BY ID"))))
  (testing "to an MBQL card on a native card that uses a card tag"
    (let [mp (with-cards (mt/metadata-provider)
               #(native-card 1 :question "SELECT * FROM VENUES WHERE PRICE = 1" %)
               #(native-card 2 :question "SELECT * FROM {{#1}} AS v" %)
               #(card 3 :question (lib/query % (lib.metadata/card % 2))))]
      (check-inlines-native (lib/native-query mp "SELECT * FROM {{#3}} AS v ORDER BY ID")))))

(defn- tags-other-than-references [query]
  (set (remove (comp #{:snippet :card} :type) (lib/template-tags query))))

(defn- with-tags [query tag-name->changes]
  (reduce-kv with-tag query tag-name->changes))

(deftest ^:parallel tags-survive-test
  (let [mp (with-snippets (mt/metadata-provider) [1 "priced" "PRICE = {{price}}"])]
    (testing "variable and field-filter tags, in an optional clause too, and a variable from inside a snippet"
      (let [query    (-> (lib/native-query mp (str "SELECT * FROM VENUES WHERE {{snippet: priced}} AND {{category}}"
                                                   " [[AND ID > {{min_id}}]] ORDER BY ID"))
                         (with-tags {"price"    {:type :number, :default "2"}
                                     "category" {:type :dimension, :widget-type :number/=
                                                 :field-id (mt/id :venues :category_id)}
                                     "min_id"   {:type :number}}))
            inlined (check-inlines-native
                      query
                      nil
                      [{:type :number/=, :target [:variable [:template-tag "price"]], :value [1]}]
                      [{:type :number/=, :target [:dimension [:template-tag "category"]], :value [7]}
                       {:type :number/=, :target [:variable [:template-tag "min_id"]], :value [10]}])]
        (is (= (tags-other-than-references query) (set (lib/template-tags inlined))))))
    (testing "a table tag"
      (let [query    (-> (lib/native-query mp "SELECT * FROM {{venues}} WHERE {{snippet: priced}} ORDER BY ID")
                         (with-tags {"venues" {:type :table, :table-id (mt/id :venues)}
                                     "price"  {:type :number, :default "2"}}))
            inlined (check-inlines-native query)]
        (is (= (tags-other-than-references query) (set (lib/template-tags inlined))))))))

(deftest ^:parallel native-card-under-mbql-test
  (let [mp (-> (with-snippets (mt/metadata-provider) [1 "cheap" "PRICE = 1"])
               (with-cards #(native-card 1 :question "SELECT * FROM VENUES WHERE {{snippet: cheap}}" %)
                           #(native-card 2 :question "SELECT * FROM CATEGORIES WHERE ID < 10" %)
                           #(native-card 3 :question "SELECT * FROM {{#2}} AS c" %)))]
    (testing "an MBQL query on a native card that uses a snippet"
      (check-inlines (lib/query mp (lib.metadata/card mp 1))))
    (testing "a join against a native card that uses a card tag"
      (check-inlines (joined-with-card mp 3)))))

(defn- card-tag-card [mp id sql]
  (card id :question (lib/native-query mp sql)))

(deftest ^:parallel missing-native-reference-test
  (let [base    (mt/metadata-provider)
        mp      (-> (with-snippets base [1 "cheap" "PRICE = 1"])
                    (with-cards #(native-card 1 :question "SELECT * FROM VENUES WHERE {{snippet: cheap}}" %)))
        on-card (lib.tu/mock-metadata-provider base {:cards [(card-tag-card mp 2 "SELECT * FROM {{#1}} AS v")]})]
    (doseq [[description reference query]
            [["a snippet that has been deleted" {:kind :snippet, :id 1}
              (without-referenced-entities (lib/native-query mp "SELECT * FROM VENUES WHERE {{snippet: cheap}}"))]
             ["a card tag to a card that has been deleted" {:kind :card, :id 1}
              (without-referenced-entities (lib/native-query mp "SELECT * FROM {{#1}} AS v"))]
             ["a card tag to a card whose card tag points at a deleted card" {:kind :card, :id 1}
              (lib/native-query on-card "SELECT * FROM {{#2}} AS v")]]]
      (testing description
        (is (=? {:message (re-pattern (str "(?i).*" (name (:kind reference)) " " (:id reference) ".*"))
                 :data    {:type :invalid-query, :reason :missing-reference, :reference reference}}
                (inline-failure query)))))))

(deftest ^:parallel malformed-template-test
  (let [mp (lib.tu/mock-metadata-provider (mt/metadata-provider)
                                          {:native-query-snippets [{:id 1, :name "unbalanced"
                                                                    :content "PRICE = 1 [[AND ID = {{id}}"}]})
        failure (inline-failure (lib/native-query mp "SELECT * FROM VENUES WHERE {{snippet: unbalanced}}"))]
    (is (=? {:data {:type :invalid-query, :reason :malformed-template}} failure))
    (is (not (contains? (:data failure) :reference)))))

(deftest ^:parallel unresolved-tag-test
  (testing "a snippet tag naming no snippet"
    (let [failure (inline-failure
                   (lib/native-query (mt/metadata-provider) "SELECT * FROM VENUES WHERE {{snippet: cheap}}"))]
      (is (=? {:message #"(?i).*snippet: cheap.*"
               :data    {:type :invalid-query, :reason :unresolved-tag, :tag-name "snippet: cheap"}}
              failure))
      (is (not (contains? (:data failure) :reference))))))

(deftest ^:parallel card-tag-that-cannot-be-inlined-test
  (testing "a card whose SQL contains template syntax, which would be read as tags once inlined"
    (let [mp (with-cards (mt/metadata-provider)
               #(card 1 :question (lib/filter (table % :venues) (lib/= (field % :venues :name) "{{name}}"))))]
      (is (=? {:message #"(?i).*card 1.*"
               :data    {:type      :invalid-query
                         :reason    :template-syntax-in-card-sql
                         :reference {:kind :card, :id 1}}}
              (inline-failure (lib/native-query mp "SELECT * FROM {{#1}} AS v"))))))
  (testing "a native card with a date filter default, which inlining would fix in time"
    (let [mp (with-cards (mt/metadata-provider)
               #(card 1 :question (-> (lib/native-query % "SELECT * FROM CHECKINS WHERE {{date}}")
                                      (with-tag "date" {:type :dimension, :widget-type :date/all-options
                                                        :field-id (mt/id :checkins :date), :default "past30days"}))))]
      (is (=? {:message #"(?i).*card 1.*"
               :data    {:type      :invalid-query
                         :reason    :card-date-filter-default
                         :reference {:kind :card, :id 1}}}
              (inline-failure (lib/native-query mp "SELECT * FROM {{#1}} AS c")))))))

(deftest ^:parallel circular-reference-test
  (let [base (mt/metadata-provider)]
    (testing "snippets that include each other"
      (let [mp (lib.tu/mock-metadata-provider
                base {:native-query-snippets
                      [{:id 1, :name "a", :content "PRICE = 1 OR {{snippet: b}}"
                        :template-tags {"snippet: b" {:name "snippet: b", :display-name "b", :type :snippet
                                                      :snippet-name "b", :snippet-id 2}}}
                       {:id 2, :name "b", :content "PRICE = 2 OR {{snippet: a}}"
                        :template-tags {"snippet: a" {:name "snippet: a", :display-name "a", :type :snippet
                                                      :snippet-name "a", :snippet-id 1}}}]})]
        (is (=? {:message #"(?i).*snippet 1.*"
                 :data    {:type      :circular-reference
                           :reason    :circular-reference
                           :reference {:kind :snippet, :id 1}}}
                (inline-failure (lib/native-query mp "SELECT * FROM VENUES WHERE {{snippet: a}}"))))))
    (testing "cards whose card tags refer to each other"
      (let [mp (lib.tu/mock-metadata-provider base {:cards [(card-tag-card base 1 "SELECT * FROM {{#2}} AS b")
                                                            (card-tag-card base 2 "SELECT * FROM {{#1}} AS a")]})]
        (is (=? {:message #"(?i).*card 1.*"
                 :data    {:type      :circular-reference
                           :reason    :circular-reference
                           :reference {:kind :card, :id 1}}}
                (inline-failure (lib/native-query mp "SELECT * FROM {{#1}} AS a"))))))))

(deftest leftover-reference-is-a-qp-error-test
  (testing "a reference still in the result after every expansion step is a QP error, not a refusal"
    (let [mp (lib.tu/mock-metadata-provider (mt/metadata-provider)
                                            {:cards [(card 1 :question (venues-at-price-4 (mt/metadata-provider)))]})]
      (mt/with-dynamic-fn-redefs [qp.preprocess/inline-mbql-references identity]
        (let [failure (inline-failure (lib/query mp (lib.metadata/card mp 1)))]
          (is (=? {:data {:type :qp, :reference {:kind :card, :id 1}}} failure))
          (is (not (contains? (:data failure) :reason))))))))

(deftest card-tag-to-mbql-card-makes-no-warehouse-connection-test
  (let [mp       (with-cards (mt/metadata-provider) #(card 1 :question (venues-at-price-4 %)))
        query    (lib/native-query mp "SELECT * FROM {{#1}} AS v ORDER BY ID")
        before   (rows query)
        inlined (mt/with-dynamic-fn-redefs [sql-jdbc.conn/db->pooled-connection-spec
                                             (fn [& _] (throw (ex-info "Connected to the warehouse" {})))]
                   (testing "running a query does connect"
                     (is (thrown-with-msg? Exception #"Connected to the warehouse" (rows query))))
                   (qp.inline-references/inline-references query))]
    (is (= before (rows (without-referenced-entities inlined))))))

(defn- in-collection [entity collection-id]
  (assoc entity :collection-id collection-id))

(deftest unreadable-reference-test
  (let [hidden     (:id (collection/user->personal-collection (mt/user->id :crowberto)))
        base       (mt/metadata-provider)
        unreadable {:type :missing-required-permissions, :reason :unreadable-reference}
        failure    (fn [user query]
                     (mt/with-test-user user
                       (inline-failure query)))
        card-mp    (lib.tu/mock-metadata-provider
                    base {:cards [(in-collection (card 1 :question (categories-below-10 base)) hidden)]})
        on-card    (lib/query card-mp (lib.metadata/card card-mp 1))]
    (testing "a card in a collection the user cannot read"
      (is (=? {:data (assoc unreadable :reference {:kind :card, :id 1})}
              (failure :rasta on-card))))
    (testing "the same card, for a user who can read the collection"
      (is (nil? (failure :crowberto on-card))))
    (testing "a readable card that reads the unreadable card"
      (let [mp (lib.tu/mock-metadata-provider card-mp {:cards [(in-collection (card 2 :question on-card) nil)]})]
        (is (=? {:data (assoc unreadable :reference {:kind :card, :id 1})}
                (failure :rasta (lib/query mp (lib.metadata/card mp 2)))))))
    (testing "a metric in a collection the user cannot read"
      (let [mp (lib.tu/mock-metadata-provider
                base {:cards [(in-collection (card 1 :metric (lib/aggregate (venues-at-price-4 base) (lib/count)))
                                             hidden)]})]
        (is (=? {:data (assoc unreadable :reference {:kind :metric, :id 1})}
                (failure :rasta (lib/aggregate (table mp :venues) (lib.metadata/metric mp 1)))))))
    (testing "a card tag to a card in a collection the user cannot read"
      (let [mp (lib.tu/mock-metadata-provider
                base {:cards [(in-collection (native-card 1 :question "SELECT * FROM VENUES WHERE PRICE = 1") hidden)]})]
        (is (=? {:data (assoc unreadable :reference {:kind :card, :id 1})}
                (failure :rasta (lib/native-query mp "SELECT * FROM {{#1}} AS v ORDER BY ID"))))))))

(deftest unreadable-table-content-test
  (let [base (mt/metadata-provider)
        mp   (lib.tu/mock-metadata-provider base {:segments [(segment base)], :measures [(measure base)]})]
    (doseq [[reference query] [[{:kind :measure, :id 1} (lib/aggregate (table mp :venues) (lib.metadata/measure mp 1))]
                               [{:kind :segment, :id 1} (lib/filter (table mp :venues) (lib.metadata/segment mp 1))]]]
      (testing (str "a " (name (:kind reference)) " on a table the user ")
        (testing "can read"
          (mt/with-test-user :rasta
            (is (nil? (inline-failure query)))))
        (testing "cannot read"
          (mt/with-no-data-perms-for-all-users!
            (mt/with-test-user :rasta
              (is (=? {:data {:type :missing-required-permissions, :reason :unreadable-reference, :reference reference}}
                      (inline-failure query))))))))))

(deftest unreadable-snippet-test
  (let [mp    (lib.tu/mock-metadata-provider
               (mt/metadata-provider)
               {:native-query-snippets [(in-collection (snippet (mt/metadata-provider) 1 "cheap" "PRICE = 1") nil)]})
        query (lib/native-query mp "SELECT * FROM VENUES WHERE {{snippet: cheap}} ORDER BY ID")]
    (testing "a snippet, for a user with native query permissions"
      (mt/with-test-user :rasta
        (is (nil? (inline-failure query)))))
    (testing "a snippet, for a user with none"
      (mt/with-no-data-perms-for-all-users!
        (mt/with-test-user :rasta
          (is (=? {:data {:type      :missing-required-permissions
                          :reason    :unreadable-reference
                          :reference {:kind :snippet, :id 1}}}
                  (inline-failure query))))))))
