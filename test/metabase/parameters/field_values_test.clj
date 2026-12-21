(ns metabase.parameters.field-values-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.parameters.field-values :as params.field-values]
   [metabase.test :as mt]
   [metabase.warehouse-schema.db :as warehouse-schema.db]
   [metabase.warehouse-schema.models.field-values :as field-values]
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

(defn- do-with-linked-filter-list!
  "Call `f` with a function that opens a linked filter of `venues.price` and returns its values, and with the id of the
  list stored for it, last used `minutes` ago."
  [minutes f]
  (mt/with-temp-copy-of-db
    (let [field (t2/select-one :model/Field :id (mt/id :venues :price))
          open  #(:values (params.field-values/get-or-create-linked-filter-field-values!
                           field [{:field-id (mt/id :categories :name) :op := :value "BBQ"}]))]
      (open)
      ;; a scan before the last use, which then decides alone
      (t2/update! (t2/table-name :model/FieldValues) {:field_id (:id field) :type "full"}
                  {:last_scanned_at (t/minus (t/offset-date-time) (t/days 1))})
      (let [id (t2/select-one-pk :model/FieldValues :field_id (:id field) :type :advanced)]
        (t2/update! (t2/table-name :model/FieldValues) {:id id}
                    {:last_used_at (t/minus (t/offset-date-time) (t/minutes minutes))})
        (f open id)))))

(deftest stored-list-is-returned-when-its-use-cannot-be-recorded-test
  (testing "a stored linked-filter list is returned"
    (do-with-linked-filter-list!
     120
     (fn [open _id]
       (testing "when the write of its last use fails"
         (is (= [[1] [2] [3]]
                (mt/with-dynamic-fn-redefs [warehouse-schema.db/stamp-field-values-used!
                                            (fn [_] (throw (ex-info "app DB write refused" {})))]
                  (open)))))
       (testing "when the write succeeds"
         (is (= [[1] [2] [3]] (open))))))))

(deftest stored-list-use-is-recorded-once-an-hour-test
  (doseq [[minutes recorded?] [[30 false] [90 true]]]
    (testing (format "opening a linked filter whose list was last used %d minutes ago records a use: %s"
                     minutes recorded?)
      (do-with-linked-filter-list!
       minutes
       (fn [open id]
         (let [last-used-at #(t2/select-one-fn :last_used_at :model/FieldValues :id id)
               before       (last-used-at)]
           (is (= [[1] [2] [3]] (open)))
           (is (= recorded? (not= before (last-used-at))))))))))

(defn- stored-advanced-field-values-call-count!
  "The number of statements that reading the stored advanced FieldValues of `n` Fields of a fresh Table issues for a
  sandboxed rasta, each last used 2 hours ago."
  [n]
  (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "fresh_table"}]
    (let [field-ids (vec (for [i (range n)]
                           (t2/insert-returning-pk! :model/Field {:table_id         table-id
                                                                  :name             (str "field_" i)
                                                                  :base_type        :type/Text
                                                                  :database_type    "VARCHAR"
                                                                  :has_field_values :list})))
          read!     #(params.field-values/field-id->field-values-for-current-user field-ids)]
      (mt/with-dynamic-fn-redefs [field-values/hash-input-for-sandbox (constantly {:sandbox "a"})
                                  params.field-values/prepare-advanced-field-values
                                  (fn [field hash-key & _]
                                    {:field_id (:id field) :type :advanced :hash_key hash-key :values ["a"]})]
        (mt/with-test-user :rasta
          (read!)
          (t2/update! (t2/table-name :model/FieldValues) {:field_id [:in field-ids]}
                      {:last_used_at (t/minus (t/offset-date-time) (t/hours 2))})
          (t2/with-call-count [call-count]
            (is (= (zipmap field-ids (repeat ["a"]))
                   (update-vals (read!) :values)))
            (call-count)))))))

(deftest stored-advanced-field-values-call-count-test
  (testing "reading the stored advanced FieldValues of more Fields issues no more statements"
    (stored-advanced-field-values-call-count! 1)
    (is (= (stored-advanced-field-values-call-count! 2)
           (stored-advanced-field-values-call-count! 6)))))
