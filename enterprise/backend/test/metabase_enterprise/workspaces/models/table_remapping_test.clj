(ns metabase-enterprise.workspaces.models.table-remapping-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.events.test-util :as events.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.warehouse-schema.workspace-copy-test-util :refer [with-copies-read]]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(deftest write-function-statement-counts-do-not-grow-with-databases-test
  (mt/with-temp [:model/Database {d1 :id} {}
                 :model/Database {d2 :id} {}
                 :model/Database {d3 :id} {}
                 :model/Database {d4 :id} {}
                 :model/Database {d5 :id} {}
                 :model/Database {d6 :id} {}]
    (let [database-ids [d1 d2 d3 d4 d5 d6]
          delete!      (fn [ids]
                         (doseq [id ids]
                           (table-remapping/upsert-table-remapping! id {:schema "s" :table "from"} {:schema "t" :table "to"}))
                         (events.tu/statement-count! #(table-remapping/delete-table-remappings-of-databases! ids)))]
      (delete! (take 1 database-ids))
      (is (= (delete! (take 2 database-ids)) (delete! (take 6 database-ids)))))))

;;; ------------------------------------------------- Link columns --------------------------------------------------

(defn- remap!
  "Insert a TableRemapping of the table named `table-name` of the Database with `db-id`, and return its id."
  [db-id table-name]
  (table-remapping/upsert-table-remapping! db-id {:schema "PUBLIC" :table table-name} {:schema "WS" :table table-name})
  (t2/select-one-pk :model/TableRemapping :database_id db-id :from_table_name table-name))

(defn- table-links
  "The link columns of the Tables of the Database with `db-id` that are part of a copy, as
  `{table-id [remapping-worktree-id remapping-target-table-id]}`."
  [db-id]
  (mdb/with-all-worktrees-scope
    (t2/select-fn->fn :id (juxt :remapping_worktree_id :remapping_target_table_id) :metabase_table
                      :db_id db-id :remapping_worktree_id [:not= nil])))

(defn- field-links
  "The link columns of the Fields of the Database with `db-id` that are part of a copy, as
  `{field-id [remapping-worktree-id remapping-target-field-id]}`."
  [db-id]
  (mdb/with-all-worktrees-scope
    (t2/select-fn->fn :id (juxt :remapping_worktree_id :remapping_target_field_id) :metabase_field
                      :table_id              [:in (t2/select-pks-vec :metabase_table :db_id db-id)]
                      :remapping_worktree_id [:not= nil])))

(defn- table-ids
  "The ids of the Table rows of the Database with `db-id`, of targets and of copies."
  [db-id]
  (mdb/with-all-worktrees-scope
    (t2/select-pks-set :metabase_table :db_id db-id)))

(deftest a-link-writes-what-readers-get-of-each-field-test
  (with-copies-read
    (mt/with-temp [:model/Database {db :id}          {}
                   :model/Table    {target :id}      {:db_id db, :schema "PUBLIC", :name "ORDERS"}
                   :model/Field    {id :id}          {:table_id target, :name "ID"}
                   :model/Field    {cased :id}       {:table_id target, :name "Total"}
                   :model/Field    {production :id}  {:table_id target, :name "PRODUCTION"}
                   :model/Field    {copy-only :id}   {:table_id target, :name "COPY_ONLY", :active false}
                   :model/Field    {json :id}        {:table_id target, :name "JSON", :base_type :type/JSON}
                   ;; named as a top-level column of the copy
                   :model/Field    _                 {:table_id target, :name "UNSTORED", :parent_id json}]
      (let [w         mdb/default-worktree-id
            field!    (fn [table-id field-name & {:as columns}]
                        (t2/insert-returning-pk! :model/Field (merge {:table_id      table-id
                                                                      :name          field-name
                                                                      :base_type     :type/Text
                                                                      :database_type "TEXT"}
                                                                     columns)))
            ;; a synced copy, which a link takes; an unlink deletes it, so each link below gets one of its own
            copy!     (fn []
                        (mdb/with-copy-rows-scope w
                          (let [copy   (t2/insert-returning-pk! :model/Table {:db_id  db,     :schema "PUBLIC"
                                                                              :name   "ORDERS", :active false})
                                x-json (field! copy "JSON" :base_type :type/JSON)]
                            {:copy   copy
                             :linked {(field! copy "ID")                           [w id]
                                      (field! copy "total")                        [w cased]
                                      (field! copy "COPY_ONLY")                    [w copy-only]
                                      (field! copy "UNSTORED")                     [w nil]
                                      x-json                                       [w json]
                                      ;; named as a top-level Field of the target
                                      (field! copy "PRODUCTION" :parent_id x-json) [w nil]}})))
            remapping (remap! db "ORDERS")
            link!     #(table-remapping/link-table-remappings! [{:id remapping, :from_table_id target, :to_table_id %}])
            {:keys [copy linked]} (copy!)]
        (testing "premise: a synced copy is a row of its worktree that names no target yet"
          (is (= {copy [w nil]} (table-links db)))
          (is (= #{[w nil]} (set (vals (field-links db))))))
        (link! copy)
        (testing "the copy names its target and the worktree of the remapping; the target is not marked"
          (is (= {copy [w target]} (table-links db))))
        (testing "each top-level Field of the copy names the top-level Field of the target with its name, in another
                  case when none has it exactly, or none; a nested Field of the copy names none; each carries the
                  worktree; no Field of the target is marked"
          (is (= linked (field-links db))))
        (testing "a link makes the Table of the copy active"
          (is (true? (mdb/with-copy-rows-scope w (t2/select-one-fn :active :model/Table :id copy)))))
        (testing "a later link marks the Fields that the Tables have then"
          (let [x-production (mdb/with-copy-rows-scope w (field! copy "PRODUCTION"))]
            (link! copy)
            (is (= (assoc linked x-production [w production])
                   (field-links db)))))
        (testing "an unlink deletes the rows of the copy"
          (table-remapping/unlink-table-remappings! [remapping])
          (is (= {} (field-links db)))
          (is (= #{target} (table-ids db))))
        (testing "so does pointing a linked TableRemapping at another copy"
          (link! (:copy (copy!)))
          (table-remapping/upsert-table-remapping! db {:schema "PUBLIC" :table "ORDERS"} {:schema "WS3" :table "ORDERS"})
          (is (= {} (field-links db)))
          (is (= #{target} (table-ids db))))
        (testing "and the delete of a linked TableRemapping"
          (let [{:keys [copy linked]} (copy!)]
            (link! copy)
            (testing "premise: the link marked them"
              (is (= {copy [w target]} (table-links db)))
              (is (= linked (field-links db)))))
          (table-remapping/delete-table-remappings-of-database! db)
          (is (= {} (field-links db)))
          (is (= #{target} (table-ids db))))
        (testing "also when this process does not know that a remapping is linked, as on another node"
          (doseq [[what delete!] {"delete-table-remapping!"
                                  #(table-remapping/delete-table-remapping! db {:schema "PUBLIC" :table "ORDERS"})
                                  "delete-table-remappings-of-database!"
                                  #(table-remapping/delete-table-remappings-of-database! db)
                                  "delete-table-remappings-of-databases!"
                                  #(table-remapping/delete-table-remappings-of-databases! [db])
                                  "delete-table-remappings-into!"
                                  #(table-remapping/delete-table-remappings-into! db "" "WS")
                                  "delete-all-table-remappings!"
                                  table-remapping/delete-all-table-remappings!
                                  "upsert-table-remapping!"
                                  #(table-remapping/upsert-table-remapping! db {:schema "PUBLIC" :table "ORDERS"}
                                                                            {:schema "WS4" :table "ORDERS"})}]
            (testing what
              (let [remapping (remap! db "ORDERS")]
                (table-remapping/link-table-remappings! [{:id            remapping
                                                          :from_table_id target
                                                          :to_table_id   (:copy (copy!))}])
                (with-copies-read
                  (delete!))
                (is (= {} (field-links db)))
                (is (= #{target} (table-ids db)))))))))))

(deftest a-link-takes-the-place-of-an-earlier-one-test
  (testing "a link of a TableRemapping to another Table deletes the Table that it was linked to before"
    (with-copies-read
      (mt/with-temp [:model/Database {db :id}     {}
                     :model/Table    {target :id} {:db_id db, :schema "PUBLIC", :name "ORDERS"}
                     :model/Field    {id :id}     {:table_id target, :name "ID"}
                     :model/Table    {copy :id}   {:db_id db, :schema "WS", :name "ORDERS"}
                     :model/Field    _            {:table_id copy, :name "ID"}
                     :model/Table    {copy-2 :id} {:db_id db, :schema "WS2", :name "ORDERS"}
                     :model/Field    {x2-id :id}  {:table_id copy-2, :name "ID"}]
        (let [remapping (remap! db "ORDERS")
              w         mdb/default-worktree-id
              link!     #(table-remapping/link-table-remappings! [{:id remapping, :from_table_id target, :to_table_id %}])]
          (link! copy)
          (testing "premise: a link marks a Table that no sync of a copy inserted"
            (is (= {copy [w target]} (table-links db))))
          (link! copy-2)
          (is (= {copy-2 [w target]} (table-links db)))
          (is (= {x2-id [w id]} (field-links db)))
          (is (= #{target copy-2} (table-ids db))))))))

(deftest a-link-marks-the-worktree-of-its-remapping-test
  (with-copies-read
    (mt/with-temp [:model/RemoteSyncWorktree {w :id}    {:branch "copies"}
                   :model/Database           {db :id}   {}
                   :model/Table              {target :id} {:db_id db, :schema "PUBLIC", :name "ORDERS"}
                   :model/Field              {f :id}    {:table_id target, :name "F"}
                   :model/Table              {copy :id} {:db_id db, :schema "WS", :name "ORDERS"}
                   :model/Field              {x :id}    {:table_id copy, :name "F"}]
      (mdb/with-worktree-scope w
        (let [remapping (remap! db "ORDERS")]
          (testing "premise: the remapping is of the worktree, and the default worktree does not see it"
            (is (some? remapping))
            (is (nil? (mdb/with-default-worktree-scope
                        (t2/select-one-pk :model/TableRemapping :database_id db)))))
          (table-remapping/link-table-remappings! [{:id remapping, :from_table_id target, :to_table_id copy}])))
      (is (= {copy [w target]} (table-links db)))
      (is (= {x [w f]} (field-links db))))))

(deftest a-link-prefers-the-field-with-the-exact-name-test
  ;; the unique key of Field names ignores case on MySQL and MariaDB, where no Table has two such Fields
  (when-not (#{:mysql :mariadb} (mdb/db-type))
    (with-copies-read
      (mt/with-temp [:model/Database {db :id}      {}
                     :model/Table    {target :id}  {:db_id db, :schema "PUBLIC", :name "ORDERS"}
                     :model/Field    {total :id}   {:table_id target, :name "Total"}
                     :model/Table    {copy :id}    {:db_id db, :schema "WS", :name "ORDERS"}
                     :model/Field    {x-lower :id} {:table_id copy, :name "total", :database_position 0}
                     :model/Field    {x-exact :id} {:table_id copy, :name "Total", :database_position 1}]
        (let [remapping (remap! db "ORDERS")]
          (table-remapping/link-table-remappings! [{:id remapping, :from_table_id target, :to_table_id copy}])
          (is (= {x-exact [mdb/default-worktree-id total], x-lower [mdb/default-worktree-id nil]}
                 (field-links db))))))))

(deftest link-statement-counts-do-not-grow-with-remappings-or-fields-test
  (with-copies-read
    (mt/with-temp [:model/Database {db :id} {}]
      (let [tables!  (fn [schema table-count field-count]
                       (let [prefix (mt/random-name)
                             ids    (t2/insert-returning-pks! :model/Table (for [i (range table-count)]
                                                                             {:db_id  db, :schema schema
                                                                              :name   (str prefix i)
                                                                              :active true}))]
                         (t2/insert! :model/Field (for [id ids, i (range field-count)]
                                                    {:table_id      id, :name (str "F" i), :base_type :type/Text
                                                     :database_type "VARCHAR"}))
                         ids))
            links!   (fn [table-count field-count]
                       (let [targets (tables! "PUBLIC" table-count field-count)
                             copies  (tables! "WS" table-count field-count)]
                         (mapv (fn [target copy]
                                 {:id (remap! db (str "T" target)), :from_table_id target, :to_table_id copy})
                               targets copies)))
            ;; each TableRemapping gets Tables of its own, so its row takes an UPDATE of its own: count what a
            ;; link runs beyond those
            updates  (fn [links]
                       (events.tu/statement-count! #(ws.db/link-table-remappings! links (t/offset-date-time))))
            counts   (fn [table-count field-count]
                       (let [links (links! table-count field-count)
                             ids   (mapv :id links)
                             link  #(events.tu/statement-count! (fn [] (table-remapping/link-table-remappings! links)))]
                         {:link   (- (link) (updates links))
                          :relink (- (link) (updates links))
                          :unlink (events.tu/statement-count! #(table-remapping/unlink-table-remappings! ids))}))]
        (counts 1 1)
        (let [few (counts 2 2)]
          (testing "with more TableRemappings"
            (is (= few (counts 6 2))))
          (testing "with more Fields in each Table"
            (is (= few (counts 2 6)))))))))
