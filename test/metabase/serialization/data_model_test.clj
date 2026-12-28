(ns metabase.serialization.data-model-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(defn- query-count [thunk]
  (t2/with-call-count [call-count]
    (thunk)
    (call-count)))

(deftest extract-fields-test
  (testing "Fields export with their references, in as many queries for many Fields as for few"
    (let [fields  (t2/select :model/Field :table_id (mt/id :venues) {:order-by [[:id :asc]]})
          extract #(into [] (serialization/export :model/Field %))
          db-name (t2/select-one-fn :name :model/Database :id (mt/id))
          [price] (extract [(t2/select-one :model/Field :id (mt/id :venues :price))])]
      (is (=? {:serdes/meta [{:model "Field"}]
               :name        "PRICE"
               :table_id    [db-name "PUBLIC" "VENUES"]}
              price))
      (is (= [:model/Field [db-name "PUBLIC" "VENUES" "PRICE"]] (serialization/key-of price)))
      (testing "(without FK targets, which take their own query)"
        (let [fields (remove :fk_target_field_id fields)]
          (is (= (query-count #(extract (take 1 fields)))
                 (query-count #(extract fields)))))))))

(deftest field-round-trip-test
  (testing "an exported Field imports back to the same references"
    (let [field            (t2/select-one :model/Field :id (mt/id :venues :category_id))
          [exported]       (into [] (serialization/export :model/Field [field]))
          [imported]       (serialization/import :model/Field [exported])]
      (is (=? {:table_id           (mt/id :venues)
               :name               "CATEGORY_ID"
               :fk_target_field_id (mt/id :categories :id)}
              imported))
      (is (nil? (:parent_id imported))))))

(deftest extract-tables-test
  (testing "Tables export their Database by name, with one query for the names of all of them"
    (let [tables (t2/select :model/Table :db_id (mt/id) {:order-by [[:id :asc]]})
          db     (t2/select-one-fn :name :model/Database :id (mt/id))]
      (is (every? #(= db (:db_id %)) (into [] (serialization/export :model/Table tables))))
      (is (= (query-count #(into [] (serialization/export :model/Table (take 1 tables))))
             (query-count #(into [] (serialization/export :model/Table tables))))))))

(deftest legacy-field-dimensions-load-test
  (testing "older exports nest a Field's Dimension under it, which loads as the Field's Dimension"
    (mt/with-model-cleanup [:model/Dimension]
      (let [db-name  (t2/select-one-fn :name :model/Database :id (mt/id))
            [field]  (into [] (serialization/export :model/Field [(t2/select-one :model/Field :id (mt/id :venues :category_id))]))
            eid      "LegacyDimension000001"]
        (serialization/load :model/Field [(assoc field :dimensions [{:entity_id               eid
                                                                     :name                    "Category"
                                                                     :type                    "external"
                                                                     :human_readable_field_id [db-name "PUBLIC" "CATEGORIES" "NAME"]}])])
        (is (=? {:field_id                (mt/id :venues :category_id)
                 :human_readable_field_id (mt/id :categories :name)
                 :type                    :external}
                (t2/select-one :model/Dimension :entity_id eid)))))))

(deftest moved-dimension-load-test
  (testing "an import moves a Dimension to the Field that has taken the name of its Field since the export"
    (mt/with-temp [:model/Database  {db-id :id}        {}
                   :model/Table     {old-table-id :id} {:db_id db-id :schema "PUBLIC" :name "BIRDS"}
                   :model/Field     {old-id :id}       {:table_id old-table-id :name "SPECIES"}
                   :model/Field     {old-shown-id :id} {:table_id old-table-id :name "COMMON_NAME"}
                   :model/Dimension {:keys [id] :as dimension} {:field_id                old-id
                                                                :type                    :external
                                                                :name                    "Species"
                                                                :human_readable_field_id old-shown-id}]
      (let [exported (into [] (serialization/export :model/Dimension [(t2/select-one :model/Dimension :id id)]))]
        (t2/update! :model/Table :id old-table-id {:name "BIRDS_OLD"})
        (mt/with-temp [:model/Table {new-table-id :id} {:db_id db-id :schema "PUBLIC" :name "BIRDS"}
                       :model/Field {new-id :id}       {:table_id new-table-id :name "SPECIES"}
                       :model/Field {new-shown-id :id} {:table_id new-table-id :name "COMMON_NAME"}]
          (serialization/load :model/Dimension exported)
          (is (=? [{:id                      id
                    :field_id                new-id
                    :human_readable_field_id new-shown-id
                    :name                    "Species"}]
                  (t2/select :model/Dimension :entity_id (:entity_id dimension))))
          (is (not (t2/exists? :model/Dimension :field_id old-id))))))))

(deftest moved-dimension-of-another-item-test
  (mt/with-temp [:model/Database  {db-id :id}    {}
                 :model/Table     {table-id :id} {:db_id db-id :schema "PUBLIC" :name "BIRDS"}
                 :model/Field     {from-id :id}  {:table_id table-id :name "WING"}
                 :model/Field     {to-id :id}    {:table_id table-id :name "TAIL"}
                 :model/Field     {other-id :id} {:table_id table-id :name "BEAK"}
                 :model/Dimension {:keys [id]}   {:field_id from-id :type :internal :name "Moves"}]
    (let [[exported] (into [] (serialization/export :model/Dimension [(t2/select-one :model/Dimension :id id)]))
          at         #(assoc-in exported [:field_id 3] %)
          field-ids  [from-id to-id other-id]
          stored     #(t2/select-fn-vec (juxt :field_id :name) :model/Dimension :field_id [:in field-ids])]
      (testing "an import never moves a Dimension that another of its Dimensions updates"
        (is (thrown? Exception
                     (serialization/load :model/Dimension [(at "TAIL")
                                                           (assoc exported :entity_id (u/generate-nano-id) :name "New")])))
        (is (= [[from-id "Moves"]] (stored))))
      (testing "an import never moves one Dimension to two Fields"
        (is (thrown? Exception (serialization/load :model/Dimension [(at "TAIL") (at "BEAK")])))
        (is (= [[from-id "Moves"]] (stored)))))))
(deftest import-database-keeps-table-remapping-settings-test
  (testing "an export leaves out the table remapping settings, and an import keeps those of the Database it updates"
    (let [settings {:database-transform-table-remapping-enabled false
                    :database-transform-table-remapping-schema  "dev"}]
      (mt/with-temp [:model/Database {id :id :as database} {:engine   :postgres
                                                            :details  {:host "localhost" :dbname "birds"}
                                                            :settings (assoc settings :database-enable-actions true)}]
        (let [exported (first (into [] (serialization/export :model/Database [database])))]
          (is (= {:database-enable-actions true} (:settings exported)))
          (serialization/load :model/Database [(update exported :settings assoc
                                                       :database-transform-table-remapping-enabled true
                                                       :database-transform-table-remapping-schema  "other")])
          (is (= (assoc settings :database-enable-actions true)
                 (t2/select-one-fn :settings :model/Database :id id))))))
    (testing "also when the Database has no other settings"
      (let [settings {:database-transform-table-remapping-enabled true
                      :database-transform-table-remapping-schema  "dev"}]
        (mt/with-temp [:model/Database {id :id :as database} {:engine   :postgres
                                                              :details  {:host "localhost" :dbname "birds"}
                                                              :settings settings}]
          (let [exported (first (into [] (serialization/export :model/Database [database])))]
            (is (nil? (:settings exported)))
            (serialization/load :model/Database [(assoc exported :description "Birds of the coast")])
            (is (= settings (t2/select-one-fn :settings :model/Database :id id)))))))))

(deftest import-databases-query-count-test
  (testing "importing a change to many Databases takes as many queries as to few, and keeps their workspace schema"
    (mt/with-model-cleanup [:model/Database]
      (let [import-changed! (fn [n]
                              (let [dbs      (t2/insert-returning-instances!
                                              :model/Database
                                              (for [i (range n)]
                                                {:name        (str "serdes database " n " " i)
                                                 :engine      :postgres
                                                 :details     {:host "localhost" :dbname (str "db" i)}
                                                 :description "original"
                                                 :settings    {:database-enable-actions   true
                                                               :database-workspace-schema (str "ws" i)}}))
                                    exported (mapv #(assoc (first (into [] (serialization/export :model/Database [%])))
                                                           :description "changed")
                                                   dbs)]
                                (is (not-any? #(contains? (:settings %) :database-workspace-schema) exported))
                                (u/prog1 (query-count #(serialization/load :model/Database exported))
                                  (is (= (into #{} (map (fn [i] ["changed" (str "ws" i)])) (range n))
                                         (into #{}
                                               (map (juxt :description (comp :database-workspace-schema :settings)))
                                               (t2/select :model/Database :id [:in (map :id dbs)])))))))]
        (import-changed! 1)
        (is (= (import-changed! 4) (import-changed! 12)))))))
