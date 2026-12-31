(ns metabase-enterprise.action-v2.data-editing-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.action-v2.actions]
   [metabase-enterprise.action-v2.api]
   [metabase-enterprise.action-v2.data-editing :as data-editing]
   [metabase-enterprise.action-v2.test-util :as action-v2.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent ArrayBlockingQueue)))

(set! *warn-on-reflection* true)

(deftest invalidate-field-values-statement-count-test
  (testing "checking 10 category columns for new values runs as many statements as checking 40, queuing only stale ones"
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mt/with-model-cleanup [:model/Table]
        (let [statements (fn [n]
                           (let [table-id  (t2/insert-returning-pk! :model/Table {:db_id db-id :name (str "editing_" n) :active true})
                                 field-ids (t2/insert-returning-pks! :model/Field
                                                                     (for [i (range n)]
                                                                       {:table_id         table-id
                                                                        :name             (str "column_" i)
                                                                        :base_type        :type/Text
                                                                        :database_type    "TEXT"
                                                                        :semantic_type    :type/Category
                                                                        :has_field_values :list}))
                                 queue     (ArrayBlockingQueue. 10)]
                             (t2/insert! :model/FieldValues (for [field-id field-ids]
                                                              {:field_id field-id :type :full :values ["known"]}))
                             (binding [data-editing/*field-value-invalidate-queue* queue]
                               (t2/with-call-count [call-count]
                                 (#'data-editing/invalidate-field-values!
                                  table-id
                                  [(into {:column_0 "new"} (for [i (range 1 n)] [(keyword (str "column_" i)) "known"]))])
                                 (is (= [[(first field-ids)]] (vec queue)))
                                 (call-count)))))]
          (statements 2)
          (is (= (statements 10) (statements 40))))))))

(deftest data-grid-update-with-required-filter-on-non-pk-column-test
  (testing "updating rows in an editable table returns the updated rows when a non-PK column is required"
    (mt/with-premium-features #{:table-data-editing}
      (action-v2.tu/with-temp-test-db!
        (let [table-id      (mt/id :categories)
              name-field-id (mt/id :categories :name)]
          (mt/with-temp-vals-in-db :model/Table table-id
                                   {:required_filter_field_id name-field-id
                                    :required_filter_set_at   (t/minus (t/offset-date-time) (t/minutes 1))}
            (let [updated (action-v2.tu/update-grouped! table-id :crowberto 200
                                                        [{:ID 1 :NAME "Updated BBQ"}])]
              (is (= [{:op "updated" :table-id table-id :row {:ID 1 :NAME "Updated BBQ"}}]
                     (:outputs updated))))))))))
