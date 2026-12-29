(ns metabase.serialization.export-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.settings.models.setting :as setting]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest export-test
  (testing "exports the objects the caller selected, in one transaction"
    (mt/with-temp [:model/Collection {coll-id :id} {:name "serdes export"}
                   :model/Card       _             {:collection_id coll-id :name "a"}
                   :model/Card       _             {:collection_id coll-id :name "b"}]
      (is (= ["a" "b"]
             (serialization/with-export-transaction
               (mapv :name (serialization/export :model/Card (t2/reducible-select :model/Card :collection_id coll-id
                                                                                  {:order-by [[:name :asc]]})))))))))

(deftest export-skips-missing-references-test
  (testing "an object whose reference has no target is left out, and the others export"
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Card       card          {:collection_id coll-id :name "card"}]
      (let [exported (into [] (serialization/export :model/Card [card (assoc card :collection_id Integer/MAX_VALUE)]))]
        (is (= ["card"] (map :name exported)))))))

(deftest export-settings-test
  (testing "settings export by key"
    (mt/with-temporary-setting-values [site-name "serdes site"]
      (is (some #{{:serdes/meta [{:model "Setting"}] :key "site-name" :value "serdes site"}}
                (into [] (serialization/export :model/Setting (setting/exportable-settings))))))))

(deftest export-transaction-isolation-test
  (testing "the export transaction is REPEATABLE READ, and the connection gets its isolation back afterwards"
    (let [isolation #(t2/with-connection [^java.sql.Connection conn] (.getTransactionIsolation conn))
          before    (isolation)]
      (is (= java.sql.Connection/TRANSACTION_REPEATABLE_READ (serialization/with-export-transaction (isolation))))
      (is (= before (isolation))))))

(deftest row-keys-test
  (testing "the key of a row, from its primary key and identity columns alone, is the key of the entity it exports to"
    (mt/with-temp [:model/Collection        {coll-id :id}  {}
                   :model/Card              {card-id :id}  {:collection_id coll-id}
                   :model/Table             {table-id :id} {:db_id (mt/id) :schema "PUBLIC" :name "row_keys_table"}
                   :model/Field             {field-id :id} {:table_id table-id :name "row_keys_field"}
                   :model/Field             {nested-id :id} {:table_id table-id :parent_id field-id :name "nested"}
                   :model/TableUserSettings {tus-id :id}   {:table_id table-id :description "described"}
                   :model/FieldUserSettings {fus-id :id}   {:field_id nested-id :description "described"}]
      (doseq [[model id] [[:model/Card card-id]
                          [:model/TableUserSettings tus-id]
                          [:model/FieldUserSettings fus-id]
                          [:model/Field nested-id]]]
        (testing model
          (let [pk       (first (t2/primary-keys model))
                ref-cols (serialization.spec/identity-columns model)]
            (is (= (mapv serialization/key-of (serialization/export-batch model [(t2/select-one model pk id)]))
                   (serialization/row-keys model [(t2/select-one (into [model pk] ref-cols) pk id)])))))))))
