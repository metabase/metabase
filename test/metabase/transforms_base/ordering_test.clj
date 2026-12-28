(ns ^:mb/driver-tests metabase.transforms-base.ordering-test
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.test :as mt]
   [metabase.test.data.sql :as sql.tx]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms-base.ordering :as ordering]
   [metabase.transforms.execute :as transforms.execute]
   [toucan2.core :as t2]))

(defn- default-schema-or-public []
  (or (:default_schema (mt/db)) "public"))

(defn- table-query [table-id]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp table-id))))

(defn- native-query [sql]
  (lib/native-query (mt/metadata-provider) sql))

(defn- orders-products-query []
  (let [mp (mt/metadata-provider)]
    (lib/join (table-query (mt/id :orders))
              (lib/join-clause (lib.metadata/table mp (mt/id :products))
                               [(lib/= (lib.metadata/field mp (mt/id :orders :product_id))
                                       (lib.metadata/field mp (mt/id :products :id)))]))))

(defn- make-transform [query & [name schema]]
  (let [name (or name (mt/random-name))
        schema (or schema (default-schema-or-public))]
    {:source {:type :query
              :query query}
     :name (str "transform_" name)
     :target {:schema schema
              :name name
              :type "table"}}))

(use-fixtures :once (fn [thunk]
                      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
                        (thunk))))

(deftest ^:parallel basic-ordering-test
  (mt/with-temp [:model/Transform {t1 :id} (make-transform
                                            (table-query (mt/id :orders)))]
    (is (= {t1 #{}}
           (:dependencies (ordering/transform-ordering #{t1} (t2/select :model/Transform :id t1)))))))

(deftest ^:parallel dependency-ordering-test
  (mt/with-temp [:model/Table {table :id} {:schema (default-schema-or-public)
                                           :name   "orders_2"}
                 :model/Field _ {:table_id table
                                 :name     "foo"}
                 :model/Transform {parent :id} (-> (make-transform
                                                    (table-query (mt/id :orders))
                                                    "orders_2")
                                                   (assoc :target_table_id table))
                 :model/Transform {child :id} (make-transform
                                               (table-query table)
                                               "orders_3")]
    (is (= {parent #{}
            child  #{parent}}
           (:dependencies (ordering/transform-ordering #{parent child} (t2/select :model/Transform :id [:in [parent child]])))))))

(deftest ^:parallel never-run-transform-with-target-table-test
  (testing "a transform that never ran has no target_table_id, and still comes before one that reads its target table"
    (mt/with-temp [:model/Table {table :id} {:db_id  (mt/id)
                                             :schema (default-schema-or-public)
                                             :name   "never_run_parent"
                                             :active false}
                   :model/Field _ {:table_id table
                                   :name     "foo"}
                   :model/Transform {parent :id} (make-transform (table-query (mt/id :orders)) "never_run_parent")
                   :model/Transform {child :id} (make-transform (table-query table) "never_run_child")]
      (is (= {parent #{}
              child  #{parent}}
             (:dependencies
              (ordering/transform-ordering #{child} (t2/select :model/Transform :id [:in [parent child]]))))))))

(defn- transform-deps-for-db [transform]
  (mt/with-metadata-provider (mt/id)
    (transforms-base.i/table-dependencies transform)))

(deftest not-run-transform-dependency-ordering-test
  (mt/test-driver (mt/normal-driver-select {:+parent :sql-jdbc})
    (testing "dependencies are correctly identified when no transforms have been run yet"
      (mt/with-temp [:model/Transform {t1 :id} (make-transform
                                                (native-query "SELECT * FROM orders LIMIT 100")
                                                "orders_transform")
                     :model/Transform {t2 :id} (make-transform
                                                (native-query "SELECT * FROM products LIMIT 100")
                                                "products_transform")
                     :model/Transform {t3 :id} (make-transform
                                                (native-query "SELECT * FROM orders_transform ot
                                                                  LEFT JOIN products p
                                                                  ON ot.product_id = p.id
                                                                  LIMIT 100")
                                                "orders_transform_products")
                     :model/Transform {t4 :id} (make-transform
                                                (native-query "SELECT * FROM orders_transform ot
                                                                  LEFT JOIN products_transform pt
                                                                  ON ot.product_id = pt.id
                                                                  LIMIT 100")
                                                "orders_transform_products_transform")]
        (is (= #{{:transform t1} {:transform t2}}
               (transform-deps-for-db (t2/select-one :model/Transform  :id t4))))
        (is (= {t1 #{}
                t2 #{}
                t3 #{t1}
                t4 #{t1 t2}}
               (:dependencies (ordering/transform-ordering #{t1 t2 t3 t4} (t2/select :model/Transform :id [:in [t1 t2 t3 t4]])))))))
    (testing "dependencies are correctly identified when some transform have been run and some haven't"
      (mt/with-temp [:model/Transform {t1 :id :as transform1} (make-transform
                                                               (native-query "SELECT * FROM checkins LIMIT 100")
                                                               "checkins_transform")
                     :model/Transform {t2 :id} (make-transform
                                                (native-query "SELECT * FROM venues LIMIT 100")
                                                "venues_transform")
                     :model/Transform {t3 :id} (make-transform
                                                (native-query "SELECT * FROM venues_transform vt
                                                                  LEFT JOIN checkins_transform ct
                                                                  ON vt.id = ct.venue_id
                                                                  LIMIT 100")
                                                "venues_transform_2")]
        (try
          (transforms.execute/execute! transform1 {:run-method :manual})
          (let [table1 (t2/select-one-pk :model/Table :name "checkins_transform")]
            (is (= #{{:table table1} {:transform t2}}
                   (transform-deps-for-db (t2/select-one :model/Transform  :id t3)))))
          (is (= {t1 #{}
                  t2 #{}
                  t3 #{t1 t2}}
                 (:dependencies (ordering/transform-ordering #{t1 t2 t3} (t2/select :model/Transform :id [:in [t1 t2 t3]])))))
          (finally
            (t2/delete! :model/Table :name "checkins_transform")))))))

(deftest ^:parallel bigquery-native-transform-dependency-ordering-test
  (mt/test-driver :biquery-cloud-sdk
    (let [[dataset] (sql.tx/qualified-name-components :bigquery-cloud-sdk nil)]
      (testing "dependencies are correctly identified when some transform have been run and some haven't"
        (mt/with-temp [:model/Transform {t1 :id} (make-transform
                                                  (native-query (format "SELECT * FROM `%s.checkins` LIMIT 100" dataset))
                                                  "checkins_transform" dataset)
                       :model/Table {table1 :id} {:schema dataset
                                                  :name   "checkins_transform"}
                       :model/Transform {t2 :id} (make-transform
                                                  (native-query (format "SELECT * FROM `%s.venues` LIMIT 100" dataset))
                                                  "venues_transform" dataset)
                       :model/Transform {t3 :id} (make-transform
                                                  (native-query (format "SELECT * FROM `%s.venues_transform` vt
                                                                            LEFT JOIN `%s.checkins_transform` ct
                                                                            ON vt.id = ct.venue_id
                                                                            LIMIT 100" dataset dataset))
                                                  "venues_transform_2" dataset)]
          (is (= #{{:table table1} {:transform t2}}
                 (transform-deps-for-db (t2/select-one :model/Transform :id t3))))
          (is (= {t1 #{}
                  t2 #{}
                  t3 #{t1 t2}}
                 (:dependencies (ordering/transform-ordering #{t1 t2 t3} (t2/select :model/Transform :id [:in [t1 t2 t3]]))))))))))

(deftest ^:parallel basic-dependencies-test
  (mt/with-temp [:model/Transform {t1 :id} (make-transform
                                            (table-query (mt/id :orders)))]
    (is (= #{{:table (mt/id :orders)}}
           (transform-deps-for-db (t2/select-one :model/Transform :id t1))))))

(deftest ^:parallel joined-dependencies-test
  (mt/test-drivers (mt/normal-drivers-with-feature :left-join)
    (mt/with-temp [:model/Transform {t1 :id} (make-transform
                                              (orders-products-query))]
      (is (= #{{:table (mt/id :orders)}
               {:table (mt/id :products)}}
             (transform-deps-for-db (t2/select-one :model/Transform :id t1)))))))

(deftest ^:parallel card-dependencies-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:transforms/table :left-join]})
    (mt/with-temp [:model/Card {card :id} {:dataset_query (orders-products-query)}
                   :model/Transform {t1 :id} (make-transform
                                              (let [mp       (mt/metadata-provider)
                                                    query    (lib/query mp (lib.metadata/card mp card))
                                                    category (m/find-first #(= (mt/id :products :category) (:id %))
                                                                           (lib/breakoutable-columns query))]
                                                (-> query
                                                    (lib/aggregate (lib/count))
                                                    (lib/breakout category))))]
      (is (= #{{:table (mt/id :orders)}
               {:table (mt/id :products)}}
             (transform-deps-for-db (t2/select-one :model/Transform :id t1)))))))

(deftest ^:parallel native-dependencies-test
  (mt/with-temp [:model/Transform {t1 :id} (make-transform
                                            (native-query (:query (qp.compile/compile (table-query (mt/id :orders))))))]
    (is (= #{{:table (mt/id :orders)}}
           (transform-deps-for-db (t2/select-one :model/Transform :id t1))))))

(deftest ^:parallel native-card-dependencies-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:transforms/table
                                                         :native-parameter-card-reference
                                                         :left-join]})
    (mt/with-temp [:model/Card {card :id} {:dataset_query (orders-products-query)}
                   :model/Transform {t1 :id} (make-transform
                                              (-> (native-query (mt/native-query-with-card-template-tag (:engine (mt/db)) (str "#" card)))
                                                  (lib/with-template-tags {(str "#" card) {:type         :card
                                                                                           :name         (str "#" card)
                                                                                           :display-name (str "#" card)
                                                                                           :card-id      card
                                                                                           :id           (str (random-uuid))}})))]
      (is (= #{{:table (mt/id :orders)}
               {:table (mt/id :products)}}
             (transform-deps-for-db (t2/select-one :model/Transform :id t1)))))))

(defn- rotations
  [v]
  (let [n (count v)
        elements (cycle v)]
    (into #{} (map #(take n (drop % elements)))
          (range n))))

(deftest ^:parallel find-cycle-test
  (let [test-graph
        {1 #{2}
         2 #{3 5}
         3 #{4}
         4 #{6}
         5 #{6}
         6 #{7}
         7 #{3}}
        cycles (rotations [3 4 6 7])]
    (is (contains? cycles
                   (ordering/find-cycle test-graph)))))

(deftest get-transform-cycle-test
  (testing "cycle is detected in transform referencing itself"
    (mt/with-temp [:model/Table {table1 :id} {:schema (default-schema-or-public)
                                              :name   "table_1"}
                   :model/Field _ {:table_id table1
                                   :name     "foo"}
                   :model/Transform {t1 :id} (-> (make-transform
                                                  (table-query table1)
                                                  "table_1")
                                                 (assoc :target_table_id table1))]
      (is (= {:cycle-str "transform_table_1"
              :cycle     [t1]}
             (ordering/get-transform-cycle (t2/select-one :model/Transform :id t1)))))))

(deftest get-transform-cycle-test-2
  (testing "cycle is caught in 2 transforms referencing each other"
    (mt/with-temp [:model/Table {table1 :id} {:schema (default-schema-or-public), :name "table_1"}
                   :model/Field _ {:table_id table1
                                   :name     "foo"}
                   :model/Table {table2 :id} {:schema (default-schema-or-public), :name "table_2"}
                   :model/Field _ {:table_id table2
                                   :name     "foo"}
                   :model/Transform {t1 :id} (-> (make-transform
                                                  (table-query table1)
                                                  "table_2")
                                                 (assoc :target_table_id table2))
                   :model/Transform {t2 :id} (-> (make-transform
                                                  (table-query table2)
                                                  "table_1")
                                                 (assoc :target_table_id table1))]
      (is (= {:cycle-str "transform_table_2 -> transform_table_1",
              :cycle     [t1 t2]}
             (ordering/get-transform-cycle (t2/select-one :model/Transform :id t1)))))))

(deftest get-transform-cycle-never-run-test
  (testing "cycle is caught in 2 transforms that never ran, which have no target_table_id"
    (mt/with-temp [:model/Table {table1 :id} {:schema (default-schema-or-public), :name "table_1"}
                   :model/Field _ {:table_id table1
                                   :name     "foo"}
                   :model/Table {table2 :id} {:schema (default-schema-or-public), :name "table_2"}
                   :model/Field _ {:table_id table2
                                   :name     "foo"}
                   :model/Transform {t1 :id} (make-transform (table-query table1) "table_2")
                   :model/Transform {t2 :id} (make-transform (table-query table2) "table_1")]
      (is (=? {:cycle [t1 t2]}
              (ordering/get-transform-cycle (t2/select-one :model/Transform :id t1)))))))

(deftest get-transform-cycle-test-3
  (testing "cycle is detected in 3 transforms referencing each other"
    (mt/with-temp [:model/Table {table1 :id} {:schema (default-schema-or-public)
                                              :name   "table_1"}
                   :model/Field _ {:table_id table1
                                   :name     "foo"}
                   :model/Table {table2 :id} {:schema (default-schema-or-public)
                                              :name   "table_2"}
                   :model/Field _ {:table_id table2
                                   :name     "foo"}
                   :model/Table {table3 :id} {:schema (default-schema-or-public)
                                              :name   "table_3"}
                   :model/Field _ {:table_id table3
                                   :name     "foo"}
                   :model/Transform {t1 :id} (-> (make-transform
                                                  (table-query table1)
                                                  "table_2")
                                                 (assoc :target_table_id table2))
                   :model/Transform {t2 :id} (-> (make-transform
                                                  (table-query table2)
                                                  "table_3")
                                                 (assoc :target_table_id table3))
                   :model/Transform {t3 :id} (-> (make-transform
                                                  (table-query table3)
                                                  "table_1")
                                                 (assoc :target_table_id table1))]
      (is (= {:cycle-str "transform_table_2 -> transform_table_1 -> transform_table_3",
              :cycle     [t1 t3 t2]}
             (ordering/get-transform-cycle (t2/select-one :model/Transform :id t1)))))))

(deftest get-transform-cycle-live-target-test
  (testing "the transform under test resolves its target live, not from a stale target_table_id"
    (mt/with-temp [:model/Table {table1 :id} {:schema (default-schema-or-public), :name "table_1"}
                   :model/Field _ {:table_id table1
                                   :name     "foo"}
                   :model/Table {table2 :id} {:schema (default-schema-or-public), :name "table_2"}
                   :model/Transform {t1 :id} (-> (make-transform
                                                  (table-query table1)
                                                  "table_2")
                                                 (assoc :target_table_id table2))]
      (let [transform (t2/select-one :model/Transform :id t1)]
        (is (nil? (ordering/get-transform-cycle transform)))
        (testing "retargeting onto its own source table is a self-cycle"
          (is (= {:cycle-str "transform_table_2"
                  :cycle     [t1]}
                 (ordering/get-transform-cycle (assoc-in transform [:target :name] "table_1")))))))))

(deftest get-transform-cycle-target-collision-test
  (testing "retargeting onto another transform's output table that we also read from is a self-cycle"
    (mt/with-temp [:model/Table {table1 :id} {:schema (default-schema-or-public), :name "table_1"}
                   :model/Field _ {:table_id table1
                                   :name     "foo"}
                   :model/Table {table2 :id} {:schema (default-schema-or-public), :name "table_2"}
                   :model/Field _ {:table_id table2
                                   :name     "foo"}
                   :model/Table {table3 :id} {:schema (default-schema-or-public), :name "table_3"}
                   :model/Transform _ (-> (make-transform
                                           (table-query table1)
                                           "table_2")
                                          (assoc :target_table_id table2))
                   :model/Transform {t2 :id} (-> (make-transform
                                                  (table-query table2)
                                                  "table_3")
                                                 (assoc :target_table_id table3))]
      (let [transform (t2/select-one :model/Transform :id t2)]
        (is (nil? (ordering/get-transform-cycle transform)))
        ;; both transforms now resolve to table_2; the one under test must win regardless of select order
        (is (= {:cycle-str "transform_table_3"
                :cycle     [t2]}
               (ordering/get-transform-cycle (assoc-in transform [:target :name] "table_2"))))))))

;;; --------------------------------------- Precomputed table_dependencies ---------------------------------------
;;; These exercise the read side in isolation (no driver / SQL parser): transforms carry their deps in the
;;; `:table_dependencies` key the way the appdb column supplies them.

(deftest ^:parallel stored-or-live-deps-test
  (testing "prefers the stored :table_dependencies value"
    (is (= [{:table 1}] (ordering/stored-or-live-deps {:table_dependencies [{:table 1}]}))))
  (testing "an empty (non-nil) stored value means \"no dependencies\""
    (is (= [] (ordering/stored-or-live-deps {:table_dependencies []}))))
  (testing "falls back to a live computation when the stored value is nil"
    (mt/with-temp [:model/Transform {id :id} (make-transform (table-query (mt/id :orders)))]
      (is (= #{{:table (mt/id :orders)}}
             (mt/with-metadata-provider (mt/id)
               (ordering/stored-or-live-deps {:id id})))))))

(deftest ^:parallel transform-ordering-reads-stored-deps-test
  (testing "transform-ordering resolves dependencies from :table_dependencies, never parsing SQL"
    (let [producer {:id 1 :target_table_id 100 :table_dependencies []}
          consumer {:id 2 :table_dependencies [{:table 100}]}]
      (is (= {1 #{} 2 #{1}}
             (:dependencies (ordering/transform-ordering #{2} [producer consumer]))))))
  (testing "a :table-ref dependency resolves to the producing transform by (db, schema, name)"
    (let [producer {:id 1 :target {:type "table" :database 10 :schema "public" :name "out"} :table_dependencies []}
          consumer {:id 2 :table_dependencies [{:table-ref {:database_id 10 :schema "public" :table "out"}}]}]
      (is (= {1 #{} 2 #{1}}
             (:dependencies (ordering/transform-ordering #{2} [producer consumer]))))))
  (testing "an empty stored value yields no dependencies"
    (is (= {1 #{}}
           (:dependencies (ordering/transform-ordering #{1} [{:id 1 :table_dependencies []}]))))))

(deftest lazy-table-dependencies-backfill-test
  (testing "a transform with no cached :table_dependencies is reported in :uncached and persisted"
    (mt/test-driver (mt/normal-driver-select {:+parent :sql-jdbc})
      (mt/with-temp [:model/Transform {id :id} (make-transform
                                                (table-query (mt/id :orders)))]
        ;; simulate a row created before the column existed
        (t2/update! (t2/table-name :model/Transform) :id id {:table_dependencies nil})
        (mt/with-metadata-provider (mt/id)
          (let [all (t2/select [:model/Transform :id :target :target_table_id :created_at :table_dependencies])
                {:keys [uncached]} (ordering/transform-ordering #{id} all)]
            (is (contains? uncached id))
            (ordering/persist-table-dependencies! uncached)
            (is (= [{:table (mt/id :orders)}]
                   (t2/select-one-fn :table_dependencies :model/Transform :id id)))))))))

;;; The tests below are about which Table a transform that never ran is taken to write. Their transforms are rows
;;; built by hand, as in `transform-ordering-reads-stored-deps-test`, and their Tables belong to temporary Databases.

(defn- table-target [db-id schema table-name]
  (cond-> {:type "table" :schema schema :name table-name}
    db-id (assoc :database db-id)))

(defn- reader-row [id table-id]
  {:id id :table_dependencies [{:table table-id}]})

(defn- dependencies-of-all [transforms]
  (:dependencies (ordering/transform-ordering (into #{} (map :id) transforms) transforms)))

(deftest ^:parallel never-run-transform-target-schema-test
  (mt/with-temp [:model/Database {db :id} {}
                 :model/Table {in-public :id} {:db_id db :schema "public" :name "tickets"}
                 :model/Table {in-other :id}  {:db_id db :schema "other" :name "tickets"}
                 :model/Table {no-schema :id} {:db_id db :schema nil :name "tickets"}]
    (testing "a transform that never ran writes only the Table that has the schema of its target, or no schema"
      (is (= {1 #{}, 2 #{}, 3 #{1}, 4 #{}, 5 #{2}}
             (dependencies-of-all [{:id 1 :target (table-target db "public" "tickets") :table_dependencies []}
                                   {:id 2 :target (table-target db nil "tickets") :table_dependencies []}
                                   (reader-row 3 in-public)
                                   (reader-row 4 in-other)
                                   (reader-row 5 no-schema)]))))))

(deftest ^:parallel never-run-transform-target-database-test
  (mt/with-temp [:model/Database {db-1 :id} {}
                 :model/Database {db-2 :id} {}
                 :model/Table {in-db-1 :id} {:db_id db-1 :schema "public" :name "tasks"}
                 :model/Table {in-db-2 :id} {:db_id db-2 :schema "public" :name "tasks"}]
    (testing "a transform that never ran writes only the Table in the Database of its target"
      (is (= {1 #{}, 2 #{1}, 3 #{}}
             (dependencies-of-all [{:id 1 :target (table-target db-1 "public" "tasks") :table_dependencies []}
                                   (reader-row 2 in-db-1)
                                   (reader-row 3 in-db-2)]))))))

(deftest ^:parallel never-run-transform-target-letter-case-test
  (mt/with-temp [:model/Database {db :id} {}
                 :model/Table {table :id} {:db_id db :schema "public" :name "Notes"}]
    (testing "a transform that never ran writes a Table only when its target has the schema and name in the same case"
      (is (= {1 #{}, 2 #{}, 3 #{}, 4 #{1}}
             (dependencies-of-all [{:id 1 :target (table-target db "public" "Notes") :table_dependencies []}
                                   {:id 2 :target (table-target db "public" "notes") :table_dependencies []}
                                   {:id 3 :target (table-target db "PUBLIC" "Notes") :table_dependencies []}
                                   (reader-row 4 table)]))))))

(deftest ^:parallel never-run-transform-target-without-database-test
  (mt/with-temp [:model/Database {db-1 :id} {}
                 :model/Database {db-2 :id} {}
                 :model/Table {in-db-1 :id} {:db_id db-1 :schema "public" :name "labels"}
                 :model/Table {in-db-2 :id} {:db_id db-2 :schema "public" :name "labels"}]
    (testing "a query transform that never ran and whose target names no Database writes to its source Database"
      (is (= {1 #{}, 2 #{}, 3 #{1}}
             (dependencies-of-all [{:id                 1
                                    :source_type        :native
                                    :source_database_id db-2
                                    :target             (table-target nil "public" "labels")
                                    :table_dependencies []}
                                   (reader-row 2 in-db-1)
                                   (reader-row 3 in-db-2)]))))
    (testing "the Database that the target names is used, not the source Database"
      (is (= {1 #{}, 2 #{1}, 3 #{}}
             (dependencies-of-all [{:id                 1
                                    :source_type        :native
                                    :source_database_id db-2
                                    :target             (table-target db-1 "public" "labels")
                                    :table_dependencies []}
                                   (reader-row 2 in-db-1)
                                   (reader-row 3 in-db-2)]))))))

(deftest ^:parallel stored-target-table-id-is-kept-test
  (mt/with-temp [:model/Database {db :id} {}
                 :model/Table {stored :id} {:db_id db :schema "public" :name "badges"}
                 :model/Table {named :id}  {:db_id db :schema "public" :name "teams"}]
    (testing "a transform with a stored target_table_id writes that Table, also when its target names another Table"
      (is (= {1 #{}, 2 #{1}, 3 #{}}
             (dependencies-of-all [{:id                 1
                                    :target             (table-target db "public" "teams")
                                    :target_table_id    stored
                                    :table_dependencies []}
                                   (reader-row 2 stored)
                                   (reader-row 3 named)]))))))

(deftest ^:parallel never-run-transforms-target-lookup-statements-test
  (mt/with-temp [:model/Database {db :id} {}
                 :model/Table {table-1 :id} {:db_id db :schema "public" :name "brands"}
                 :model/Table {table-2 :id} {:db_id db :schema "public" :name "issues"}
                 :model/Table {table-3 :id} {:db_id db :schema "public" :name "cities"}]
    (let [never-run  [{:id 1 :target (table-target db "public" "brands") :table_dependencies []}
                      {:id 2 :target (table-target db "public" "issues") :table_dependencies [{:table table-1}]}
                      {:id 3 :target (table-target db "public" "cities") :table_dependencies [{:table table-2}]}]
          statements (fn [transforms]
                       (t2/with-call-count [call-count]
                         (is (= {1 #{}, 2 #{1}, 3 #{2}}
                                (dependencies-of-all transforms)))
                         (call-count)))]
      (testing "one statement reads the target Tables of all transforms that never ran"
        (is (= 1
               (statements never-run))))
      (testing "no statement is issued when every transform has a stored target_table_id"
        (is (= 0
               (statements (mapv #(assoc %1 :target_table_id %2) never-run [table-1 table-2 table-3]))))))))
