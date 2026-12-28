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
  (testing "a Dimension whose Field's name belongs to another Field since its export moves to that Field"
    (let [field-of (fn [table-id field-name]
                     {:table_id table-id :name field-name :base_type :type/Integer :database_type "INTEGER"})]
      (mt/with-temp [:model/Database  {db-id :id}        {}
                     :model/Table     {old-table-id :id} {:db_id db-id :schema "PUBLIC" :name "ORDERS"}
                     :model/Field     {old-id :id}       (field-of old-table-id "STATUS")
                     :model/Field     {old-shown-id :id} (field-of old-table-id "LABEL")
                     :model/Dimension {:keys [id] :as dimension} {:field_id                old-id
                                                                  :type                    :external
                                                                  :name                    "Status"
                                                                  :human_readable_field_id old-shown-id}]
        (let [exported (into [] (serialization/export :model/Dimension [(t2/select-one :model/Dimension :id id)]))]
          (t2/update! :model/Table :id old-table-id {:name "ORDERS_OLD"})
          (mt/with-temp [:model/Table {new-table-id :id} {:db_id db-id :schema "PUBLIC" :name "ORDERS"}
                         :model/Field {new-id :id}       (field-of new-table-id "STATUS")
                         :model/Field {new-shown-id :id} (field-of new-table-id "LABEL")]
            (serialization/load :model/Dimension exported)
            (is (=? [{:id                      id
                      :field_id                new-id
                      :human_readable_field_id new-shown-id
                      :name                    "Status"}]
                    (t2/select :model/Dimension :entity_id (:entity_id dimension))))
            (is (not (t2/exists? :model/Dimension :field_id old-id)))))))))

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
