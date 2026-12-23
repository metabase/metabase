(ns metabase.warehouse-schema.db-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.warehouse-schema.db :as warehouse-schema.db]
   [toucan2.core :as t2]))

(deftest table-locations-by-row-id-test
  (let [location (fn [table-id] (into {} (t2/select-one [:model/Table :id :db_id :schema] :id table-id)))]
    (mt/with-temp [:model/Field {field-1 :id} {:table_id (mt/id :venues)}
                   :model/Field {field-2 :id} {:table_id (mt/id :venues)}
                   :model/Field {field-3 :id} {:table_id (mt/id :people)}
                   :model/Card  {no-table :id} {:table_id nil}]
      (testing "each row has the location of its Table, also when several rows share one"
        (is (= {field-1 (location (mt/id :venues))
                field-2 (location (mt/id :venues))
                field-3 (location (mt/id :people))}
               (warehouse-schema.db/table-locations-by-row-id :model/Field [field-1 field-2 field-3]))))
      (testing "a row with no Table, and an id with no row, have no entry"
        (is (nil? (t2/select-one-fn :table_id :model/Card :id no-table)))
        (is (= {} (warehouse-schema.db/table-locations-by-row-id :model/Card [no-table Integer/MAX_VALUE]))))
      (testing "no ids"
        (is (= {} (warehouse-schema.db/table-locations-by-row-id :model/Field []))))
      (testing "more ids than one partition"
        (let [read #(warehouse-schema.db/table-locations-by-row-id :model/Field [field-1 field-2 field-3])]
          (is (= (read)
                 (mt/with-partition-size 2 (read)))))))))

(deftest ^:synchronized reads-over-partitions-test
  (let [table-ids (into #{} (take 5) (t2/select-pks-vec :model/Table :db_id (mt/id) {:order-by [[:id :asc]]}))
        field-ids (into [] (take 5) (t2/select-pks-vec :model/Field :table_id [:in table-ids] {:order-by [[:id :asc]]}))]
    (testing "rows ordered by Table first keep their order"
      (let [f #(warehouse-schema.db/field-ids-for-tables-ordered table-ids :alphabetical)]
        (is (= (f) (mt/with-partition-size 2 (f))))))
    (testing "rows ordered within each Table keep their order there"
      (let [f #(update-vals (group-by :table_id (warehouse-schema.db/active-fields-for-tables table-ids))
                            (partial map :id))]
        (is (= (f) (mt/with-partition-size 2 (f))))))
    (testing "rows in id order keep that order over partitions, also for ids given in another order"
      (let [f #(map :id (warehouse-schema.db/fields-filter-settings (vec (reverse field-ids))))]
        (is (= (sort field-ids) (f) (mt/with-partition-size 2 (f))))))
    (testing "maps and sets hold every row"
      (doseq [f [#(warehouse-schema.db/fields-by-ids field-ids)
                 #(warehouse-schema.db/pk-field-ids-by-table (vec table-ids))
                 #(warehouse-schema.db/field-ids-for-tables (vec table-ids))]]
        (is (= (f) (mt/with-partition-size 2 (f))))))
    (testing "updates add up the rows of every partition"
      (mt/with-temp [:model/Table {table-id :id} {}
                     :model/Field {id-1 :id} {:table_id table-id}
                     :model/Field {id-2 :id} {:table_id table-id}
                     :model/Field {id-3 :id} {:table_id table-id}
                     :model/Field {id-4 :id} {:table_id table-id}
                     :model/Field {id-5 :id} {:table_id table-id}]
        (let [ids [id-1 id-2 id-3 id-4 id-5]]
          (is (= 5 (warehouse-schema.db/set-fields-active! ids false)))
          (is (= 5 (mt/with-partition-size 2 (warehouse-schema.db/set-fields-active! ids true))))
          (is (= #{true} (t2/select-fn-set :active :model/Field :id [:in ids])))
          (doseq [id ids]
            (t2/insert! :model/FieldValues {:field_id id :type :full :values ["a"]}))
          (let [scanned-at (t/offset-date-time 2026 1 2 3 4 5 0 (t/zone-offset 0))]
            (is (= 5 (mt/with-partition-size 2
                       (warehouse-schema.db/stamp-full-field-values-scanned! ids scanned-at))))
            (is (= #{(t/instant scanned-at)}
                   (into #{} (map t/instant)
                         (t2/select-fn-set :last_scanned_at :model/FieldValues :field_id [:in ids]))))))))))

(deftest fk-target-lookups-in-worktree-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-temp [:model/Database {db-id :id}     {}
                     :model/Table    {table-id :id}  {:db_id db-id}
                     :model/Field    {target :id}    {:table_id table-id :name "TARGET"}
                     :model/Field    {other :id}     {:table_id table-id :name "OTHER"}
                     :model/Field    {stored :id}    {:table_id table-id :name "STORED" :fk_target_field_id target}
                     :model/Field    {moved-in :id}  {:table_id table-id :name "MOVED_IN" :fk_target_field_id other}
                     :model/Field    {moved-out :id} {:table_id table-id :name "MOVED_OUT" :fk_target_field_id target}
                     :model/Field    {unset :id}     {:table_id table-id :name "UNSET" :fk_target_field_id target}
                     :model/Field    {added :id}     {:table_id table-id :name "ADDED"}
                     :model/Field    {reset :id}     {:table_id table-id :name "RESET" :fk_target_field_id target}]
        (mdb/with-worktree-scope worktree-id
          (t2/insert! :model/FieldUserSettings
                      (for [[field-id target-id] [[moved-in target] [moved-out other] [unset nil] [added target]
                                                  [reset target]]]
                        {:field_id field-id :fk_target_field_id target-id :fk_target_field_id_set true}))
          (testing "a worktree finds each Field by the FK target it reads, stored or user-set, once"
            (is (= (sort [stored moved-in added reset])
                   (sort (map :id (warehouse-schema.db/fields-targeting [target]))))))
          (testing "the ids of the targeting Fields are one SELECT: MySQL runs an IN over a UNION once for each row read"
            (is (nil? (:union-all (warehouse-schema.db/targeting-field-ids-query [target])))))
          (testing "a worktree's Fields keep fk_target_field_id and drop the view's stored and user-set FK targets"
            (is (= #{:fk_target_field_id}
                   (into #{}
                         (filter #(re-find #"fk_target_field_id" (name %)))
                         (keys (t2/select-one :model/Field :id stored)))))))
        (testing "the main app finds the Fields by their stored FK target"
          (is (= #{stored moved-out unset reset}
                 (into #{} (map :id) (warehouse-schema.db/fields-targeting [target])))))))))

(deftest clear-user-settings-fk-targets-in-worktree-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-temp [:model/Database {db-id :id}    {}
                     :model/Table    {table-id :id} {:db_id db-id}
                     :model/Field    {target :id}   {:table_id table-id}
                     :model/Field    {stored :id}   {:table_id table-id :fk_target_field_id target}
                     :model/Field    {added :id}    {:table_id table-id}]
        (mdb/with-worktree-scope worktree-id
          (t2/insert! :model/FieldUserSettings {:field_id stored :semantic_type :type/FK :semantic_type_set true})
          (t2/insert! :model/FieldUserSettings
                      {:field_id added :fk_target_field_id target :fk_target_field_id_set true})
          (testing "a worktree clears the user-set FK targets and FK semantic types of the Fields targeting the Fields"
            (is (= 2 (warehouse-schema.db/clear-user-settings-fk-targets-to-fields! [target])))
            (is (= {stored [nil nil] added [nil nil]}
                   (t2/select-fn->fn :field_id (juxt :semantic_type :fk_target_field_id)
                                     :model/FieldUserSettings :field_id [:in [stored added]])))))))))

(deftest flags-a-worktree-can-set-read-as-stored-or-set-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-temp [:model/Database {db-id :id}         {}
                     :model/Table    {hidden :id}        {:db_id db-id :name "HIDDEN" :show_in_getting_started false}
                     :model/Table    {shown :id}         {:db_id db-id :name "SHOWN" :show_in_getting_started true}
                     :model/Table    {set-shown :id}     {:db_id db-id :name "SET_SHOWN" :show_in_getting_started false}
                     :model/Table    {set-hidden :id}    {:db_id db-id :name "SET_HIDDEN" :show_in_getting_started true}
                     :model/Field    {folded :id}        {:table_id hidden :name "FOLDED" :json_unfolding false}
                     :model/Field    {unfolded :id}      {:table_id hidden :name "UNFOLDED" :json_unfolding true}
                     :model/Field    {set-unfolded :id}  {:table_id hidden :name "SET_UNFOLDED" :json_unfolding false}
                     :model/Field    {set-folded :id}    {:table_id hidden :name "SET_FOLDED" :json_unfolding true}]
        (mdb/with-worktree-scope worktree-id
          (t2/insert! :model/TableUserSettings [{:table_id set-shown :show_in_getting_started true}
                                                {:table_id set-hidden :show_in_getting_started false}])
          (t2/insert! :model/FieldUserSettings [{:field_id set-unfolded :json_unfolding true}
                                                {:field_id set-folded :json_unfolding false}])
          (testing "a worktree reads the flag of each Table as stored, or as the worktree set it"
            (is (= {hidden false, shown true, set-shown true, set-hidden false}
                   (t2/select-pk->fn :show_in_getting_started :model/Table :id [:in [hidden shown set-shown set-hidden]]))))
          (testing "a worktree reads the flag of each Field as stored, or as the worktree set it"
            (is (= {folded false, unfolded true, set-unfolded true, set-folded false}
                   (t2/select-pk->fn :json_unfolding :model/Field :id [:in [folded unfolded set-unfolded set-folded]])))))))))
