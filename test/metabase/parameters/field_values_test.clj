(ns metabase.parameters.field-values-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.config.core :as config]
   [metabase.parameters.field-values :as params.field-values]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(defn- field-values-call-count
  "The number of statements reading the FieldValues of `n` Fields of a fresh Table issues for rasta, with fresh ids."
  [n]
  (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "fresh_table"}]
    (let [field-ids (vec (for [i (range n)]
                           (t2/insert-returning-pk! :model/Field {:table_id         table-id
                                                                  :name             (str "field_" i)
                                                                  :base_type        :type/Text
                                                                  :database_type    "VARCHAR"
                                                                  :has_field_values :list})))]
      (t2/insert! :model/FieldValues (for [field-id field-ids]
                                       {:field_id field-id :type :full :values ["a" "b"]}))
      (mt/with-test-user :rasta
        (t2/with-call-count [call-count]
          (is (= (set field-ids)
                 (set (keys (params.field-values/field-id->field-values-for-current-user field-ids)))))
          (call-count))))))

(deftest field-id->field-values-for-current-user-call-count-test
  (testing "reading the FieldValues of more Fields of a fresh Table issues no more statements"
    (field-values-call-count 1)
    (is (= (field-values-call-count 2)
           (field-values-call-count 6)))))

(defn- stale-field-values-call-count!
  "The number of statements getting the FieldValues of `n` Fields of a fresh Table issues for rasta, each Field's full
  FieldValues unused for 60 days and kept active by another FieldValues of it used today."
  [n]
  (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "fresh_table"}]
    (let [field-ids (vec (for [i (range n)]
                           (t2/insert-returning-pk! :model/Field {:table_id         table-id
                                                                  :name             (str "field_" i)
                                                                  :base_type        :type/Text
                                                                  :database_type    "VARCHAR"
                                                                  :has_field_values :list})))]
      (t2/insert! :model/FieldValues (for [field-id field-ids]
                                       {:field_id     field-id
                                        :type         :full
                                        :values       ["a" "b"]
                                        :last_used_at (t/minus (t/offset-date-time) (t/days 60))}))
      (t2/insert! :model/FieldValues (for [field-id field-ids]
                                       {:field_id     field-id
                                        :type         :advanced
                                        :hash_key     "recent"
                                        :values       ["a"]
                                        :last_used_at (t/offset-date-time)}))
      (let [fields (t2/select :model/Field :id [:in field-ids])]
        (mt/with-test-user :rasta
          (t2/with-call-count [call-count]
            (is (= (set field-ids)
                   (set (keys (params.field-values/get-or-create-field-values-by-field-id! fields)))))
            (call-count)))))))

(deftest get-or-create-field-values-by-field-id-stale-call-count-test
  (testing "getting the stale but active FieldValues of more Fields of a fresh Table issues no more statements"
    (stale-field-values-call-count! 1)
    (is (= (stale-field-values-call-count! 2)
           (stale-field-values-call-count! 6)))))

(def ^:private copied-orders
  "A production table, and a copy of it with other values."
  ["CREATE TABLE PUBLIC.ORDERS (ID INT PRIMARY KEY, STATUS VARCHAR(20))"
   "INSERT INTO PUBLIC.ORDERS VALUES (1, 'prod-1'), (2, 'prod-2')"
   "CREATE SCHEMA WS"
   "CREATE TABLE WS.PUBLIC__ORDERS (ID INT, STATUS VARCHAR(20))"
   "INSERT INTO WS.PUBLIC__ORDERS VALUES (1, 'copy-1'), (2, 'copy-2')"])

(defn- copy-tu
  "The var named `fn-name` of the enterprise helpers for tests of copied tables."
  [fn-name]
  (requiring-resolve (symbol "metabase-enterprise.workspaces.table-copy-test-util" (name fn-name))))

(deftest field-values-of-a-copied-table-need-read-permission-test
  (when config/ee-available?
    (mt/with-premium-features #{:workspaces}
      ((copy-tu :do-with-warehouse!)
       copied-orders
       (fn [database]
         (sync/sync-database! (:id database))
         (let [table-id  (t2/select-one-pk :model/Table :db_id (:id database) :name "ORDERS")
               status-id (t2/select-one-pk :model/Field :table_id table-id :name "STATUS")
               values    (fn [user]
                           (mt/with-no-data-perms-for-all-users!
                             (mt/with-test-user user
                               (update-vals (params.field-values/field-id->field-values-for-current-user [status-id])
                                            :values))))]
           (t2/update! :model/Field :id status-id {:has_field_values :list})
           (testing "before the copy, a user with no data permissions gets no values"
             (is (= {} (values :rasta))))
           ((copy-tu :remap!) database "ORDERS")
           ((copy-tu :record-copy!) database "ORDERS")
           (testing "after the copy, an admin gets the values of the copy"
             (is (= {status-id ["copy-1" "copy-2"]} (values :crowberto))))
           (testing "after the copy, a user with no data permissions gets no values"
             (is (= {} (values :rasta))))))))))
