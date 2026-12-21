(ns metabase.sync.metadata-sync.merge-stats-test
  (:require
   [clojure.test :refer :all]
   [metabase.sync.db :as sync.db]
   [metabase.sync.metadata-sync.hashes :as hashes]
   [metabase.sync.metadata-sync.merge :as merge]
   [metabase.sync.metadata-sync.merge-stats :as merge-stats]
   [metabase.sync.metadata-sync.stats :as stats]
   [metabase.sync.metadata-sync.tables :as tables]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(def ^:private everything [{:from nil :to nil}])

(def ^:private orders-entry
  {:schema "public" :name "orders"
   :fields [{:path ["status"] :base_type "type/Text" :database_type "TEXT" :has_field_values "list"}
            {:path ["kind"] :base_type "type/Text" :database_type "TEXT" :has_field_values "list"}]})

(defn- merge-tables! [db-id]
  (merge/merge-tables! db-id {:covers everything
                              :tables [(assoc orders-entry :hash (tables/entry-hash orders-entry))]}))

(defn- stats-entry [stats-values]
  (merge {:schema "public" :name "orders" :hash (stats/stats-hash stats-values)} stats-values))

(defn- merge-stats!
  [db-id stats-values]
  (merge-stats/merge-stats! db-id {:covers everything
                                   :tables (if stats-values [(stats-entry stats-values)] [])}))

(defn- orders [db-id]
  (t2/select-one :model/Table :db_id db-id :name "orders"))

(defn- full-values
  "The values of the `:full` FieldValues of each Field of `orders` that has them, by name."
  [db-id]
  (into {}
        (keep (fn [{field-id :id field-name :name}]
                (when-let [fv (t2/select-one :model/FieldValues :field_id field-id :type :full)]
                  [field-name (:values fv)])))
        (t2/select :model/Field :table_id (:id (orders db-id)))))

(deftest stats-replace-the-row-count-and-the-values-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (merge-tables! db-id)
    (is (=? {:stats_tables_updated 1 :field_values_inserted 1 :field_values_updated 0}
            (merge-stats! db-id {:estimated_row_count 3
                                 :field_values        [{:field ["status"] :values ["a" "b"]}]})))
    (is (=? {:estimated_row_count 3} (orders db-id)))
    (is (= {"status" ["a" "b"]} (full-values db-id)))
    (testing "new values and a new row count replace the old"
      (is (=? {:stats_tables_updated 1 :field_values_inserted 1 :field_values_updated 1}
              (merge-stats! db-id {:estimated_row_count 5
                                   :field_values        [{:field ["status"] :values ["c"]}
                                                         {:field ["kind"] :values ["x"] :has_more_values true}]})))
      (is (=? {:estimated_row_count 5} (orders db-id)))
      (is (= {"status" ["c"] "kind" ["x"]} (full-values db-id)))
      (is (true? (t2/select-one-fn :has_more_values :model/FieldValues
                                   :field_id (t2/select-one-pk :model/Field :table_id (:id (orders db-id)) :name "kind")
                                   :type :full))))
    (testing "values the sender does not send are left alone"
      (is (=? {:field_values_inserted 0 :field_values_updated 1}
              (merge-stats! db-id {:estimated_row_count 5 :field_values [{:field ["status"] :values ["d"]}]})))
      (is (= {"status" ["d"] "kind" ["x"]} (full-values db-id))))
    (testing "the same stats again write nothing"
      (is (=? {:stats_tables_updated 0 :field_values_inserted 0 :field_values_updated 0}
              (merge-stats! db-id {:estimated_row_count 5 :field_values [{:field ["status"] :values ["d"]}]}))))
    (testing "a Table in the covered ranges with no entry loses its row count, and keeps its values"
      (is (=? {:stats_tables_cleared 1 :field_values_inserted 0 :field_values_updated 0} (merge-stats! db-id nil)))
      (is (=? {:estimated_row_count nil} (orders db-id)))
      (is (= {"status" ["d"] "kind" ["x"]} (full-values db-id))))))

(deftest a-table-that-was-not-merged-is-left-alone-test
  (mt/with-temp [:model/Database {db-id :id}    {}
                 :model/Table    {table-id :id} {:db_id db-id :schema "public" :name "orders" :estimated_row_count 7}]
    (is (=? {:stats_tables_updated 0} (merge-stats! db-id {:estimated_row_count 3})))
    (is (=? {:estimated_row_count 7} (t2/select-one :model/Table :id table-id)))))

(deftest a-field-that-cannot-have-field-values-keeps-its-stored-values-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (merge-tables! db-id)
    (let [field-id (fn [field-name] (t2/select-one-pk :model/Field :table_id (:id (orders db-id)) :name field-name))]
      (doseq [field-name ["status" "kind"]]
        (t2/insert! :model/FieldValues {:field_id (field-id field-name) :type :full :values ["old"]}))
      (t2/update! :model/Field :id (field-id "status") {:visibility_type :sensitive})
      (merge-stats! db-id {:estimated_row_count 3
                           :field_values        [{:field ["status"] :values ["new"]}
                                                 {:field ["kind"] :values ["new"]}]})
      (testing "a Field that can have field values gets the sent values"
        (is (= ["new"] (get (full-values db-id) "kind"))))
      (testing "a sensitive Field keeps the values of its existing row"
        (is (= ["old"] (get (full-values db-id) "status")))))))

(deftest new-values-clear-the-time-of-the-last-scan-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (merge-tables! db-id)
    (let [field-id   (t2/select-one-pk :model/Field :table_id (:id (orders db-id)) :name "status")
          scan-time  #(t2/select-one-fn :last_scanned_at :model/FieldValues :field_id field-id :type :full)
          merge-list (fn [row-count values]
                       (merge-stats! db-id {:estimated_row_count row-count
                                            :field_values        [{:field           ["status"]
                                                                   :values          values
                                                                   :has_more_values true}]}))]
      (t2/insert! :model/FieldValues {:field_id        field-id
                                      :type            :full
                                      :values          ["a"]
                                      :has_more_values true
                                      :last_scanned_at #t "2030-01-01T00:00:00Z"})
      (testing "the values that the row already holds keep it"
        (is (=? {:stats_tables_updated 1 :field_values_updated 0} (merge-list 1 ["a"])))
        (is (some? (scan-time))))
      (testing "other values, which no scan here read, clear it"
        (is (=? {:field_values_updated 1} (merge-list 2 ["b"])))
        (is (nil? (scan-time)))))))

(deftest an-edit-before-the-merge-is-not-taken-for-the-merges-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (merge-tables! db-id)
    (let [{table-id :id} (orders db-id)]
      ;; an edit on the receiver after its request was made, before the answer is applied; stamped later: a test runs
      ;; in one transaction, where the app DB's now does not move
      (t2/update! :model/Field {:table_id table-id :name "status"}
                  {:description "Edited" :updated_at #t "2037-01-01T00:00:00Z"})
      (merge-stats! db-id {:estimated_row_count 3 :field_values []})
      (testing "a merge that does not undo the edit does not store the token of the edit, so the next request sees it"
        (is (= "Edited" (t2/select-one-fn :description :model/Field :table_id table-id :name "status")))
        (is (not= (get (hashes/change-tokens [table-id]) table-id)
                  (t2/select-one-fn :tables_token :model/MetadataSyncMergedHash :table_id table-id)))))))

(deftest the-fields-of-a-table-with-no-values-are-not-read-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (let [people-entry (assoc orders-entry :name "people")]
      (merge/merge-tables! db-id {:covers everything
                                  :tables (mapv #(assoc % :hash (tables/entry-hash %)) [orders-entry people-entry])})
      (let [read-ids (atom [])
            read     (mt/original-fn #'sync.db/top-level-fields-of-tables)
            with-values    (stats-entry {:estimated_row_count 1 :field_values [{:field ["status"] :values ["a"]}]})
            without-values (assoc (stats-entry {:estimated_row_count 2 :field_values []}) :name "people")]
        (mt/with-dynamic-fn-redefs [sync.db/top-level-fields-of-tables (fn [table-ids]
                                                                         (swap! read-ids into table-ids)
                                                                         (read table-ids))]
          (is (=? {:stats_tables_updated 2 :field_values_inserted 1}
                  (merge-stats/merge-stats! db-id {:covers everything :tables [with-values without-values]}))))
        (is (= [(:id (orders db-id))] @read-ids))
        (testing "its row count is still merged"
          (is (= 2 (t2/select-one-fn :estimated_row_count :model/Table :db_id db-id :name "people"))))))))
