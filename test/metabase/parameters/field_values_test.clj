(ns metabase.parameters.field-values-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.config.core :as config]
   [metabase.models.interface :as mi]
   [metabase.parameters.field-values :as params.field-values]
   [metabase.permissions.core :as perms]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.warehouse-schema.workspace-copy-test-util :refer [link-tables! with-copies-read]]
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

(deftest field-id->field-values-for-current-user-reads-permissions-once-test
  (testing "reading the FieldValues of Fields without restrictions checks their query permission once"
    (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "fresh_table"}]
      (let [field-ids (vec (for [i (range 2)]
                             (t2/insert-returning-pk! :model/Field {:table_id         table-id
                                                                    :name             (str "field_" i)
                                                                    :base_type        :type/Text
                                                                    :database_type    "VARCHAR"
                                                                    :has_field_values :list})))
            checks    (atom 0)
            queryable (mt/original-fn #'params.field-values/queryable-fields)]
        (t2/insert! :model/FieldValues (for [field-id field-ids]
                                         {:field_id field-id :type :full :values ["a" "b"]}))
        (mt/with-dynamic-fn-redefs [params.field-values/queryable-fields (fn [fields]
                                                                           (swap! checks inc)
                                                                           (queryable fields))]
          (mt/with-test-user :rasta
            (is (= (set field-ids)
                   (set (keys (params.field-values/field-id->field-values-for-current-user field-ids)))))))
        (is (= 1 @checks))))))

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
   "CREATE SCHEMA \"mb__isolation_ws\""
   "CREATE TABLE \"mb__isolation_ws\".PUBLIC__ORDERS (ID INT, STATUS VARCHAR(20))"
   "INSERT INTO \"mb__isolation_ws\".PUBLIC__ORDERS VALUES (1, 'copy-1'), (2, 'copy-2')"])

(defn- copy-tu
  "The var named `fn-name` of the enterprise helpers for tests of copied tables."
  [fn-name]
  (requiring-resolve (symbol "metabase-enterprise.workspaces.table-copy-test-util" (name fn-name))))

(deftest field-values-of-a-copied-table-need-query-permission-test
  (when config/ee-available?
    (mt/with-premium-features #{:workspaces}
      ;; the default worktree reads the copy only in workspace mode
      (mt/with-temp-env-var-value! [mb-workspaces-enabled "true"]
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
             ((copy-tu :sync-copy!) database "ORDERS")
             (testing "after the copy, an admin gets the values of the copy, once a list of them is stored"
               (is (= {} (values :crowberto)))
               (mt/with-test-user :crowberto
                 (params.field-values/get-or-create-field-values-for-current-user!
                  (t2/select-one :model/Field :id status-id)))
               (is (= {status-id ["copy-1" "copy-2"]} (values :crowberto))))
             (testing "after the copy, a user with no data permissions gets no values"
               (is (= {} (values :rasta)))))))))))

(deftest field-values-need-query-permission-test
  (when config/ee-available?
    (mt/with-premium-features #{:advanced-permissions}
      (mt/with-no-data-perms-for-all-users!
        (mt/with-group-for-user [metadata-group :lucky]
          (mt/with-group-for-user [query-group :rasta]
            (perms/set-database-permission! metadata-group (mt/id) :perms/view-data :blocked)
            (perms/set-database-permission! metadata-group (mt/id) :perms/create-queries :no)
            (perms/set-database-permission! metadata-group (mt/id) :perms/manage-table-metadata :yes)
            (perms/set-database-permission! query-group (mt/id) :perms/view-data :unrestricted)
            (perms/set-database-permission! query-group (mt/id) :perms/create-queries :query-builder)
            (with-copies-read
              (mt/with-temp [:model/Table {table-id :id :as table} {:db_id (mt/id) :name "fresh_table"}
                             :model/Field {field-id :id}           {:table_id         table-id
                                                                    :name             "STATUS"
                                                                    :base_type        :type/Text
                                                                    :database_type    "VARCHAR"
                                                                    :has_field_values :list}
                             :model/Table copy                     {:db_id (mt/id) :name "fresh_table_copy"}
                             :model/Field {copy-field-id :id}      {:table_id      (:id copy)
                                                                    :name          "STATUS"
                                                                    :base_type     :type/Text
                                                                    :database_type "VARCHAR"}]
                (t2/insert! :model/FieldValues {:field_id field-id :type :full :values ["stored-full"]})
                (let [values (fn [user]
                               (mt/with-test-user user
                                 (update-vals (params.field-values/field-id->field-values-for-current-user [field-id])
                                              :values)))]
                  (testing "premise: the metadata user can read the Field and cannot query its Table"
                    (mt/with-test-user :lucky
                      (is (mi/can-read? (t2/hydrate (t2/select-one :model/Field :id field-id) :table :can_read)))
                      (is (not (mi/can-query? (t2/hydrate (t2/select-one :model/Table :id table-id) :can_query))))))
                  (testing "without a linked copy"
                    (testing "a user who can query the Table gets the values"
                      (is (= {field-id ["stored-full"]} (values :rasta))))
                    (testing "a user who can only manage the metadata of the Table gets no values"
                      (is (= {} (values :lucky)))))
                  (t2/insert! :model/FieldValues {:field_id copy-field-id :type :full :values ["copy-value"]})
                  (link-tables! table copy)
                  (testing "with a linked copy"
                    (testing "a user who can query the Table gets the values of the copy"
                      (is (= {field-id ["copy-value"]} (values :rasta))))
                    (testing "a user who can only manage the metadata of the Table gets no values"
                      (is (= {} (values :lucky))))))))))))))
