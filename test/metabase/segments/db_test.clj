(ns metabase.segments.db-test
  (:require
   [clojure.test :refer :all]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.segments.db :as segments.db]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- insert-segments!
  "The ids of `n` new Segments, filtering on a new Field, of the Table with `table-id`, of the Database with `db-id`."
  [db-id table-id n]
  (let [field-id (t2/insert-returning-pk! :model/Field {:table_id table-id :name "F" :base_type :type/Integer
                                                        :database_type "INTEGER"})
        mp       (lib-be/application-database-metadata-provider db-id)]
    (vec (for [i (range n)]
           (t2/insert-returning-pk! :model/Segment
                                    {:name       (str "S" i)
                                     :table_id   table-id
                                     :creator_id (mt/user->id :crowberto)
                                     :definition (lib/filter (lib/query mp (lib.metadata/table mp table-id))
                                                             (lib/not-null (lib.metadata/field mp field-id)))})))))

(deftest ^:synchronized reads-over-partitions-test
  (mt/with-temp [:model/Database {db-1 :id}    {}
                 :model/Database {db-2 :id}    {}
                 :model/Database {db-3 :id}    {}
                 :model/Database {other-db :id} {}
                 :model/Table    {t-1 :id}     {:db_id db-1 :name "T1"}
                 :model/Table    {t-2 :id}     {:db_id db-1 :name "T2"}
                 :model/Table    {t-3 :id}     {:db_id db-2 :name "T3"}
                 :model/Table    {t-4 :id}     {:db_id db-2 :name "T4"}
                 :model/Table    {other-t :id} {:db_id other-db :name "Other"}]
    (mt/with-model-cleanup [:model/Segment]
      (let [on-1  (insert-segments! db-1 t-1 2)
            on-3  (insert-segments! db-2 t-3 1)
            on-4  (insert-segments! db-2 t-4 1)
            _     (insert-segments! other-db other-t 1)
            sorts #(vec (sort %))]
        (testing "the Segments of Tables, over partitions; a Table with none adds none, and other Tables' are left out"
          (let [f #(sorts (segments.db/segment-ids-of-tables [t-1 t-2 t-3 t-4]))]
            (is (= (sorts (concat on-1 on-3 on-4)) (f)))
            (is (= (f) (mt/with-partition-size 2 (f))))))
        (testing "the Segments of Databases, over partitions; a Database with no Tables adds none, and other Databases' are left out"
          (let [f #(sorts (segments.db/segment-ids-of-databases [db-1 db-3 db-2]))]
            (is (= (sorts (concat on-1 on-3 on-4)) (f)))
            (is (= (f) (mt/with-partition-size 2 (f))))))))))
