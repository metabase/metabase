(ns metabase.serialization.card-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojure.walk :as walk]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.column :as lib.metadata.column]
   [metabase.queries.models.card.metadata :as card.metadata]
   [metabase.queries.serialization :as queries.serialization]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.protocol.stub :as protocol.stub]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(defn- query-count [thunk]
  (t2/with-call-count [call-count]
    (thunk)
    (call-count)))

(defn- venues-query []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/filter (lib/> (lib.metadata/field mp (mt/id :venues :price)) 1))
        (lib/breakout (lib.metadata/field mp (mt/id :venues :category_id))))))

(defn- extract-one [model-name entity]
  (let [[x] (into [] (serialization/export model-name [entity]))]
    (when (instance? Throwable x)
      (throw x))
    x))

(deftest card-round-trip-test
  (testing "a Card exports its query with references and imports back to the same query"
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Card       card          {:collection_id coll-id :dataset_query (venues-query)}]
      (let [exported (extract-one :model/Card card)
            db-name  (t2/select-one-fn :name :model/Database :id (mt/id))
            [row]    (serialization/import :model/Card [exported])]
        (is (=? {:dataset_query {:database db-name
                                 :stages   [{:source-table [db-name "PUBLIC" "VENUES"]}]}}
                exported))
        (is (not (contains? exported :database_id)))
        (is (=? {:collection_id coll-id
                 :dataset_query {:database (mt/id)
                                 :stages   [{:source-table (mt/id :venues)}]}}
                row))))))

(deftest extract-cards-query-count-test
  (testing "exporting Cards takes as many queries for many Cards as for few"
    (mt/with-temp [:model/Collection {coll-id :id} {}]
      (let [cards   (vec (for [i (range 8)]
                           (t2/insert-returning-instance! :model/Card {:name                   (str "Card " i)
                                                                       :collection_id          coll-id
                                                                       :creator_id             (mt/user->id :rasta)
                                                                       :display                :table
                                                                       :dataset_query          (venues-query)
                                                                       :visualization_settings {}})))
            extract #(into [] (serialization/export :model/Card %))]
        (try
          (is (every? map? (extract cards)))
          (is (= (query-count #(extract (take 2 cards)))
                 (query-count #(extract cards))))
          (finally
            (t2/delete! :model/Card :id [:in (map :id cards)])))))))

(deftest snippet-card-template-tag-test
  (testing "a snippet's card template tags carry the card's entity id on export, and the local id on import"
    (mt/with-temp [:model/Card               {card-id :id card-eid :entity_id} {}
                   :model/NativeQuerySnippet snippet {:name          "snippet"
                                                      :content       (str "SELECT * FROM {{#" card-id "-orders}}")
                                                      :template_tags {(str "#" card-id "-orders")
                                                                      {:type         :card
                                                                       :name         (str "#" card-id "-orders")
                                                                       :display-name "Orders"
                                                                       :card-id      card-id
                                                                       :id           "aaaa"}}}]
      (let [exported (extract-one :model/NativeQuerySnippet snippet)
            [row]    (serialization/import :model/NativeQuerySnippet [exported])]
        (is (= (str "SELECT * FROM {{#" card-eid "-orders}}") (:content exported)))
        (is (= (str "SELECT * FROM {{#" card-id "-orders}}") (:content row)))
        (is (=? {(str "#" card-id "-orders") {:card-id card-id}} (:template_tags row)))))))

(deftest document-links-test
  (testing "a document's card embeds and smart links export as entity paths and import back to ids"
    (mt/with-temp [:model/Card     {card-id :id card-eid :entity_id} {}
                   :model/Document document {:name         "doc"
                                             :content_type "application/json+vnd.prose-mirror"
                                             :document     {:type    "doc"
                                                            :content [{:type "cardEmbed" :attrs {:id card-id}}
                                                                      {:type  "smartLink"
                                                                       :attrs {:entityId (mt/id :venues)
                                                                               :model    "table"}}]}}]
      (let [exported (extract-one :model/Document (t2/select-one :model/Document :id (:id document)))
            [row]    (serialization/import :model/Document [exported])]
        (is (=? {:document {:content [{:attrs {:id [{:model "Card" :id card-eid}]}}
                                      {:attrs {:entityId [{:model "Database"} {:model "Schema"} {:model "Table" :id "VENUES"}]}}]}}
                exported))
        (is (=? {:content [{:attrs {:id card-id}}
                           {:attrs {:entityId (mt/id :venues)}}]}
                (:document row)))))))

(deftest model-reimport-keeps-inferred-metadata-test
  (testing "re-importing an unchanged model keeps the metadata its query infers, with the overrides of its export"
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Card       {card-id :id} {:collection_id coll-id :type :model :dataset_query (venues-query)}]
      (let [card     (t2/select-one :model/Card :id card-id)
            exported (extract-one :model/Card (update card :result_metadata
                                                      #(mapv (fn [col] (assoc col :display_name (str "Model " (:name col)))) %)))]
        (serialization/load :model/Card [exported])
        (let [metadata (t2/select-one-fn :result_metadata :model/Card :id card-id)]
          (is (= (map :base_type (:result_metadata card)) (map :base_type metadata)))
          (is (not-any? #(= :type/* (:base_type %)) metadata))
          (is (every? #(str/starts-with? (:display_name %) "Model ") metadata)))
        (testing "and an import of the overrides it stores infers nothing"
          (let [inferred (atom 0)]
            (mt/with-dynamic-fn-redefs [card.metadata/infer-metadata-with-model-overrides
                                        (fn [& _] (swap! inferred inc) nil)]
              (serialization/load :model/Card [exported]))
            (is (zero? @inferred))))))))

(deftest import-of-changed-native-query-resets-metadata-test
  (testing "an import that changes the query of a native Card, with the metadata it stores, resets that metadata to NULL"
    (let [mp       (mt/metadata-provider)
          metadata [{:name "ID" :display_name "Venue ID" :base_type :type/BigInteger}
                    {:name "NAME" :display_name "Venue name" :base_type :type/Text}]]
      (doseq [card-type [:question :model]]
        (testing card-type
          (mt/with-temp [:model/Collection {coll-id :id} {}
                         :model/Card       card          {:collection_id   coll-id
                                                          :type            card-type
                                                          :dataset_query   (lib/native-query mp "SELECT ID, NAME FROM VENUES")
                                                          :result_metadata metadata}]
            (let [exported (extract-one :model/Card card)]
              (serialization/load :model/Card [(assoc-in exported [:dataset_query :stages 0 :native]
                                                         "SELECT ID, NAME FROM VENUES ORDER BY ID")])
              (is (=? {:dataset_query   {:stages [{:native "SELECT ID, NAME FROM VENUES ORDER BY ID"}]}
                       :result_metadata nil}
                      (t2/select-one :model/Card :id (:id card)))))))))))

(defn- orders-habit-analysis
  "A Habit analysis of the orders table, with a condition on `TOTAL` and a breakout by `PRODUCT_ID`."
  []
  (let [mp     (mt/metadata-provider)
        base   (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        column (fn [column-name] (m/find-first (comp #{column-name} :name) (lib/returned-columns base)))]
    {:kind              :habit
     :base-query        base
     :date-range        (lib/time-interval (column "CREATED_AT") -100 :year)
     :counting          :person
     :columns.person    (lib.metadata.column/column-unique-key (column "USER_ID"))
     :columns.timestamp (lib.metadata.column/column-unique-key (column "CREATED_AT"))
     :habit.active      {:name "big" :conditions [(lib/> (column "TOTAL") 100)]}
     :habit.values      :count
     :granularity       :day
     :breakout          (lib/ref (column "PRODUCT_ID"))}))

(defn- integers
  "The integers anywhere in `x`."
  [x]
  (let [acc (volatile! #{})]
    (walk/postwalk #(do (when (int? %) (vswap! acc conj %)) %) x)
    @acc))

(defn- export-analysis
  "`analysis` exported by the transform of `product_analysis`, against the app DB."
  [analysis]
  (first ((:export queries.serialization/product-analysis-transform) serialization/app-db-store nil [analysis] {})))

(defn- without-uuids
  "`x` without the `:lib/uuid`s of its maps."
  [x]
  (walk/postwalk #(cond-> % (map? %) (dissoc :lib/uuid)) x))

(deftest product-analysis-round-trip-test
  (testing "a product analysis exports with references and loads back to the same analysis and query"
    (mt/with-model-cleanup [:model/Card]
      (let [{card-id :id} (mt/user-http-request :crowberto :post 200 "card"
                                                {:name                   (mt/random-name)
                                                 :type                   :product-analysis
                                                 :display                :line
                                                 :visualization_settings {}
                                                 :product_analysis       (orders-habit-analysis)})
            card     (t2/select-one :model/Card :id card-id)
            db-name  (t2/select-one-fn :name :model/Database :id (mt/id))
            orders   [db-name "PUBLIC" "ORDERS"]
            exported (extract-one :model/Card card)]
        (is (=? {:base-query   {:database db-name
                                :stages   [{:source-table orders}]}
                 :date-range   [:time-interval {} [:field {} (conj orders "CREATED_AT")] -100 :year]
                 :habit.active {:conditions [[:> {} [:field {} (conj orders "TOTAL")] 100]]}
                 :breakout     [:field {} (conj orders "PRODUCT_ID")]}
                (:product_analysis exported)))
        (testing "the only integers in the exported analysis are the literals of its date range and condition"
          (is (= #{-100 100} (integers (:product_analysis exported)))))
        (serialization/load :model/Card [exported])
        (let [loaded (t2/select-one :model/Card :id card-id)]
          (is (= (without-uuids (:product_analysis card))
                 (without-uuids (:product_analysis loaded))))
          (testing "saving the loaded analysis compiles the query the card stores"
            (mt/user-http-request :crowberto :put 200 (str "card/" card-id)
                                  {:product_analysis (:product_analysis loaded)})
            (is (= (without-uuids (:dataset_query loaded))
                   (without-uuids (t2/select-one-fn :dataset_query :model/Card :id card-id))))))))))

(deftest product-analysis-import-with-local-ids-test
  (testing "an exported product analysis imports with the ids of the importing instance"
    (let [db-name  (t2/select-one-fn :name :model/Database :id (mt/id))
          orders   [db-name "PUBLIC" "ORDERS"]
          exported (export-analysis (orders-habit-analysis))
          store    (protocol.stub/stub-store
                    {:database (constantly 1)
                     :table    (fn [table-ref] (when (= orders table-ref) 2))
                     :field    (fn [field-ref] ({(conj orders "TOTAL")      3
                                                 (conj orders "PRODUCT_ID") 4
                                                 (conj orders "CREATED_AT") 5} field-ref))})
          [imported] ((:import queries.serialization/product-analysis-transform) store nil [exported] {})]
      (is (=? {:kind         :habit
               :base-query   {:database 1
                              :stages   [{:source-table 2}]}
               :date-range   [:time-interval {:lib/uuid string?} [:field {:lib/uuid string?} 5] -100 :year]
               :habit.active {:conditions [[:> {:lib/uuid string?} [:field {:lib/uuid string?} 3] 100]]}
               :breakout     [:field {:lib/uuid string?} 4]}
              imported)))))

(deftest cohorts-analysis-round-trip-test
  (testing "a Cohorts analysis exports its events with references and imports back with ids"
    (let [mp         (mt/metadata-provider)
          base       (lib/query mp (lib.metadata/table mp (mt/id :orders)))
          column     (fn [column-name] (m/find-first (comp #{column-name} :name) (lib/returned-columns base)))
          analysis   {:kind                :cohorts
                      :base-query          base
                      :date-range          (lib/time-interval (column "CREATED_AT") -100 :year)
                      :counting            :person
                      :columns.person      (lib.metadata.column/column-unique-key (column "USER_ID"))
                      :columns.timestamp   (lib.metadata.column/column-unique-key (column "CREATED_AT"))
                      :cohorts.start       {:name "big" :conditions [(lib/> (column "TOTAL") 100)]}
                      :cohorts.return      {:name nil :conditions [(lib/> (column "QUANTITY") 2)]}
                      :cohorts.return-rule :or-later
                      :cohorts.view        :curves
                      :cohorts.lines       :average
                      :cohorts.x-axis      :date
                      :cohorts.values      :count
                      :granularity         :week}
          db-name    (t2/select-one-fn :name :model/Database :id (mt/id))
          orders     [db-name "PUBLIC" "ORDERS"]
          exported   (export-analysis analysis)
          [imported] ((:import queries.serialization/product-analysis-transform)
                      serialization/app-db-store nil [exported] {})]
      (is (=? {:date-range     [:time-interval {} [:field {} (conj orders "CREATED_AT")] -100 :year]
               :cohorts.start  {:conditions [[:> {} [:field {} (conj orders "TOTAL")] 100]]}
               :cohorts.return {:conditions [[:> {} [:field {} (conj orders "QUANTITY")] 2]]}}
              exported))
      (testing "the only integers in the exported analysis are the literals of its date range and conditions"
        (is (= #{-100 100 2} (integers exported))))
      (is (=? {:kind                :cohorts
               :date-range          [:time-interval {} [:field {} (mt/id :orders :created_at)] -100 :year]
               :cohorts.start       {:conditions [[:> {} [:field {} (mt/id :orders :total)] 100]]}
               :cohorts.return      {:conditions [[:> {} [:field {} (mt/id :orders :quantity)] 2]]}
               :cohorts.return-rule :or-later
               :cohorts.view        :curves
               :cohorts.lines       :average
               :cohorts.x-axis      :date
               :cohorts.values      :count
               :granularity         :week}
              imported)))))

(deftest product-analysis-import-schema-validation-test
  (let [db-name  (t2/select-one-fn :name :model/Database :id (mt/id))
        orders   [db-name "PUBLIC" "ORDERS"]
        exported (assoc (export-analysis (orders-habit-analysis)) :granularity "decade")
        store    (protocol.stub/stub-store {:database (constantly 1)
                                            :table    (constantly 2)
                                            :field    (constantly 3)})
        import   #((:import queries.serialization/product-analysis-transform) store nil [exported] %)]
    (testing "an analysis this instance's schema rejects is refused"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"does not match this Metabase's product analysis schema"
                            (import {}))))
    (testing ":skip-schema-validation? imports it anyway"
      (is (=? [{:granularity :decade
                :base-query  {:database 1 :stages [{:source-table 2}]}}]
              (import {:skip-schema-validation? true}))))
    (testing "the export holds the base query's table by reference"
      (is (= orders (get-in exported [:base-query :stages 0 :source-table]))))))

(deftest product-analysis-dependencies-test
  (testing "a Card depends on the Tables and Fields its product analysis reads"
    (is (= #{[:model/Table (mt/id :orders)]
             [:model/Field (mt/id :orders :created_at)]
             [:model/Field (mt/id :orders :total)]
             [:model/Field (mt/id :orders :product_id)]}
           (->> (queries.serialization/export-dependencies [{:product_analysis (orders-habit-analysis)}])
                first
                (filter (comp #{:model/Table :model/Field} first))
                set))))
  (testing "an exported Card depends on the Card its product analysis reads from"
    (let [card-eid "AAAAAAAAAAAAAAAAAAAAA"]
      (is (= [#{[:model/Card card-eid]}]
             (queries.serialization/import-dependencies
              [{:product_analysis {:base-query {:lib/type :mbql/query
                                                :database "db"
                                                :stages   [{:lib/type    :mbql.stage/mbql
                                                            :source-card card-eid}]}}}]))))))

(defn- habit-analysis-with-display-settings
  "[[orders-habit-analysis]] whose display settings title the `TOTAL` column and link it to the Card with `card-id`."
  [card-id]
  (assoc (orders-habit-analysis)
         :display.settings
         {:column_settings {(str "[\"ref\",[\"field\"," (mt/id :orders :total) ",null]]")
                            {:column_title   "Total"
                             :click_behavior {:type "link" :linkType "question" :targetId card-id}}}}))

(deftest product-analysis-display-settings-round-trip-test
  (testing "the display settings of a product analysis export with references and import back with ids"
    (mt/with-temp [:model/Card       {target-id :id target-eid :entity_id} {}
                   :model/Collection {coll-id :id}                          {}
                   :model/Card       card                                   {:collection_id    coll-id
                                                                             :type             :product-analysis
                                                                             :product_analysis (habit-analysis-with-display-settings target-id)}]
      (let [db-name  (t2/select-one-fn :name :model/Database :id (mt/id))
            exported (extract-one :model/Card card)
            [row]    (serialization/import :model/Card [exported])]
        (is (= {:column_settings {(str "[\"ref\",[\"field\",[\"" db-name "\",\"PUBLIC\",\"ORDERS\",\"TOTAL\"],null]]")
                                  {:column_title   "Total"
                                   :click_behavior {:type "link" :linkType "question" :targetId target-eid}}}}
               (get-in exported [:product_analysis :display.settings])))
        (is (= {:column_settings {(str "[\"ref\",[\"field\"," (mt/id :orders :total) ",null]]")
                                  {:column_title   "Total"
                                   :click_behavior {:type "link" :linkType "question" :targetId target-id}}}}
               (get-in row [:product_analysis :display.settings])))))))

(deftest product-analysis-display-settings-dependencies-test
  (testing "a Card depends on the Card the display settings of its product analysis link to"
    (mt/with-temp [:model/Card {target-id :id target-eid :entity_id} {}]
      (let [analysis (habit-analysis-with-display-settings target-id)]
        (is (contains? (first (queries.serialization/export-dependencies [{:product_analysis analysis}]))
                       [:model/Card target-id]))
        (is (contains? (first (queries.serialization/import-dependencies
                               [{:product_analysis (export-analysis analysis)}]))
                       [:model/Card target-eid]))))))
