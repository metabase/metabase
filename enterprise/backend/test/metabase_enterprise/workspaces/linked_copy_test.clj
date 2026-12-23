(ns metabase-enterprise.workspaces.linked-copy-test
  "A worktree with a linked TableRemapping reads the copy under the ids of the table that the copy stands in for."
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [metabase.warehouse-schema.models.table :as table]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(def ^:private main-schema "public")

(def ^:private copy-schema "mb__isolation_x")

(defn- do-with-tables
  "Calls `f` with the ids of two worktrees `:worktree` and `:other`, of a Database `:db`, of the Table `:main` with the
  columns `main-columns` and of its copy `:copy` with the columns `copy-columns`, both with the Table columns `main` and
  `copy`. Columns are Field columns by name."
  [{:keys [main copy main-columns copy-columns]} f]
  (mt/with-temp [:model/Database           {db :id}       {}
                 :model/RemoteSyncWorktree {worktree :id} {:branch "copy-branch"}
                 :model/RemoteSyncWorktree {other :id}    {:branch "other-branch"}]
    (mdb/with-warehouse-tables
      (mt/with-temp [:model/Table {main-id :id} (merge {:db_id db :schema main-schema :name "orders"} main)
                     :model/Table {copy-id :id} (merge {:db_id db :schema copy-schema :name "public__orders"} copy)]
        (doseq [[table-id fields]  {main-id main-columns, copy-id copy-columns}
                [field-name field] fields]
          (t2/insert! :model/Field (merge {:table_id table-id :name field-name :base_type :type/Integer
                                           :effective_type (:base_type field :type/Integer)
                                           :database_type "X" :active true}
                                          field)))
        (mdb/with-default-worktree-scope
          (f {:db db :worktree worktree :other other :main main-id :copy copy-id}))))))

(defn- link!
  "Record the TableRemapping of `worktree` from `main` to `copy`, linked."
  [{:keys [db worktree main copy]}]
  (mdb/with-worktree-scope worktree
    (t2/insert-returning-pk! :model/TableRemapping
                             {:database_id db
                              :from_schema main-schema, :from_table_name "orders", :from_table_id main
                              :to_schema   copy-schema, :to_table_name "public__orders", :to_table_id copy})))

(defn- columns
  "The columns of the Table with `table-id` that the worktree with `worktree` reads as active: name to `ks`."
  [worktree table-id & ks]
  (mdb/with-worktree-scope worktree
    (t2/select-fn->fn :name #(select-keys % ks) :model/Field :table_id table-id :active true)))

(defn- shown-table
  "The Table with `table-id` as the worktree with `worktree` reads it."
  [worktree table-id]
  (mdb/with-worktree-scope worktree
    (t2/select-one [:model/Table :id :name :schema :active :deactivated_at :estimated_row_count] :id table-id)))

(deftest table-without-remapping-test
  (testing "no remapping: a worktree reads the table as the main app does"
    (do-with-tables
     {:main {:estimated_row_count 10} :copy {:estimated_row_count 20}
      :main-columns {"id" {} "gone" {:active false}} :copy-columns {"id" {:base_type :type/Text}}}
     (fn [{:keys [worktree main]}]
       (is (= (shown-table mdb/default-worktree-id main) (shown-table worktree main)))
       (is (= {"id" {:base_type :type/Integer}} (columns worktree main :base_type)))))))

(deftest table-with-a-copy-test
  (testing "a table and a copy: the worktree reads the copy's columns under the main id and name"
    (do-with-tables
     {:main {:estimated_row_count 10} :copy {:estimated_row_count 20}
      :main-columns {"id" {}} :copy-columns {"id" {:base_type :type/Text}}}
     (fn [{:keys [worktree other main copy] :as ids}]
       (let [before (shown-table worktree main)]
         (link! ids)
         (is (= (assoc before :estimated_row_count 20) (shown-table worktree main)))
         (is (= {"id" {:base_type :type/Text}} (columns worktree main :base_type)))
         (testing "the default worktree and another one do not"
           (doseq [reader [mdb/default-worktree-id other]]
             (is (= before (shown-table reader main)))
             (is (= {"id" {:base_type :type/Integer}} (columns reader main :base_type)))))
         (testing "no worktree lists the copy itself"
           (doseq [reader [mdb/default-worktree-id worktree other]]
             (is (nil? (shown-table reader copy))))))))))

(deftest metadata-providers-of-one-request-test
  (testing "a request that works in two worktrees gets the columns of each"
    (do-with-tables
     {:main-columns {"id" {}} :copy-columns {"id" {:base_type :type/Text}}}
     (fn [{:keys [db worktree main] :as ids}]
       (link! ids)
       (let [base-types (fn [reader]
                          (mdb/with-worktree-scope reader
                            (map :base-type (lib.metadata/fields (lib-be/application-database-metadata-provider db)
                                                                 main))))]
         (lib-be/with-metadata-provider-cache
           (is (= [:type/Text] (base-types worktree)))
           (is (= [:type/Integer] (base-types mdb/default-worktree-id)))))))))

(deftest copy-only-table-test
  (testing "a copy only: active in the worktree, under the id of the inactive main row"
    (do-with-tables
     {:main {:active false} :main-columns {"id" {:active false}} :copy-columns {"id" {}}}
     (fn [{:keys [worktree other main] :as ids}]
       (link! ids)
       (is (=? {:active true} (shown-table worktree main)))
       (is (= #{"id"} (set (keys (columns worktree main)))))
       (doseq [reader [mdb/default-worktree-id other]]
         (is (=? {:active false} (shown-table reader main))))
       (testing "when the main app gets the table later, nothing changes in the worktree"
         (let [before (shown-table worktree main)]
           (t2/update! :model/Table :id main {:active true})
           (t2/update! :model/Field {:table_id main} {:active true})
           (is (= before (shown-table worktree main)))
           (is (= #{"id"} (set (keys (columns worktree main)))))))))))

(deftest inactive-rows-of-a-linked-table-test
  (testing "the table stays active in the worktree"
    (do-with-tables
     {:main-columns {"id" {}} :copy-columns {"id" {}}}
     (fn [{:keys [worktree main copy] :as ids}]
       (link! ids)
       (testing "when the main app's table is dropped"
         (table/update-tables! [{:id main :active false}])
         (is (some? (:deactivated_at (shown-table mdb/default-worktree-id main))))
         (is (=? {:active true :deactivated_at nil} (shown-table worktree main))))
       (testing "when a sync does not see the copy"
         (mdb/with-warehouse-tables
           (table/update-tables! [{:id copy :active false}]))
         (is (=? {:active true} (shown-table worktree main)))
         (is (= #{"id"} (set (keys (columns worktree main))))))))))

(deftest deleted-remapping-test
  (testing "with the remapping deleted, the worktree reads the main rows again"
    (do-with-tables
     {:main {:active false} :main-columns {"id" {}} :copy-columns {"id" {:base_type :type/Text}}}
     (fn [{:keys [worktree main] :as ids}]
       (let [before (shown-table worktree main)
             id     (link! ids)]
         (is (=? {:active true} (shown-table worktree main)) "premise")
         (mdb/with-worktree-scope worktree
           (t2/delete! :model/TableRemapping :id id))
         (is (= before (shown-table worktree main)))
         (is (= {"id" {:base_type :type/Integer}} (columns worktree main :base_type))))))))

(deftest unlinked-remapping-test
  (testing "a remapping whose copy is not described changes nothing"
    (do-with-tables
     {:main {:estimated_row_count 10} :main-columns {"id" {}} :copy-columns {"id" {:base_type :type/Text}}}
     (fn [{:keys [worktree main] :as ids}]
       (let [before (shown-table worktree main)]
         (link! (dissoc ids :copy))
         (is (= before (shown-table worktree main)))
         (is (= {"id" {:base_type :type/Integer}} (columns worktree main :base_type))))))))

(deftest columns-of-a-linked-table-test
  (do-with-tables
   {:main-columns {"same"      {:display_name "Edited" :semantic_type :type/Category :database_position 0
                                :fingerprint {:global {:distinct-count 1}}}
                   "retyped"   {:display_name "Kept" :semantic_type :type/Category}
                   "main_only" {}
                   "copy_only" {:active false :semantic_type :type/Category}
                   "Cased"     {}}
    :copy-columns {"same"      {:semantic_type :type/Quantity :database_position 4 :database_indexed true
                                :fingerprint {:global {:distinct-count 2}}}
                   "retyped"   {:base_type :type/Float :semantic_type :type/Price}
                   "copy_only" {:semantic_type :type/Quantity}
                   "cased"     {}}}
   (fn [{:keys [worktree other main] :as ids}]
     (let [main-ids (t2/select-fn->pk :name :model/Field :table_id main)
           ks       [:id :display_name :base_type :effective_type :semantic_type :database_position :database_indexed
                     :fingerprint]
           before   (apply columns worktree main ks)
           _        (link! ids)
           shown    (apply columns worktree main ks)]
       (testing "in both, same type: the main id and the edits, with the database state of the copy"
         (is (= {:id (main-ids "same") :display_name "Edited" :base_type :type/Integer :effective_type :type/Integer
                 :semantic_type :type/Category :database_position 4 :database_indexed true
                 :fingerprint {:global {:distinct-count 2}}}
                (shown "same"))))
       (testing "in both, different type: the main id and display name, with the type and semantic type of the copy"
         (is (=? {:id (main-ids "retyped") :display_name "Kept" :base_type :type/Float :effective_type :type/Float
                  :semantic_type :type/Price}
                 (shown "retyped"))))
       (testing "in the main table only: hidden"
         (is (not (contains? shown "main_only"))))
       (testing "in the copy only: active under the id of the inactive main row, with the copy's semantic type"
         (is (=? {:id (main-ids "copy_only") :semantic_type :type/Quantity} (shown "copy_only"))))
       (testing "names match exactly"
         (is (not (contains? shown "Cased"))))
       (testing "another worktree reads the main columns"
         (is (= before (apply columns other main ks))))
       (testing "in the copy only, then the main table gets the column: the same id"
         (t2/update! :model/Field :id (main-ids "copy_only") {:active true})
         (is (=? {:id (main-ids "copy_only")} ((apply columns worktree main ks) "copy_only"))))
       (testing "an edit made in the worktree wins over both"
         (mdb/with-worktree-scope worktree
           (t2/insert! :model/FieldUserSettings {:field_id (main-ids "retyped") :semantic_type :type/Score}))
         (is (=? {:semantic_type :type/Score} ((apply columns worktree main ks) "retyped"))))
       (testing "source_field_id is the Field whose database state is read"
         (let [copy-ids (mdb/with-warehouse-tables (t2/select-fn->pk :name :model/Field :table_id (:copy ids)))]
           (is (= {"same" (copy-ids "same"), "retyped" (copy-ids "retyped"), "copy_only" (copy-ids "copy_only")
                   "main_only" (main-ids "main_only"), "Cased" (main-ids "Cased")}
                  (t2/select-fn->fn :name :source_field_id :v_worktree_field
                                    :table_id main :worktree_id worktree)))))))))

(defn- field-ids
  "The ids of the Fields of the Table with `table-id` by name, as stored."
  [table-id]
  (mdb/with-warehouse-tables
    (t2/select-fn->pk :name :model/Field :table_id table-id)))

(defn- stored-values
  "The values of every FieldValues of the Field with `field-id`, as the default worktree stores them."
  [field-id]
  (mdb/with-default-worktree-scope
    (t2/select-fn-set :values :model/FieldValues :field_id field-id)))

(deftest field-values-of-a-linked-table-test
  (do-with-tables
   {:main-columns {"a" {:has_field_values :list} "b" {:has_field_values :list} "c" {:has_field_values :list}}
    :copy-columns {"a" {} "b" {}}}
   (fn [{:keys [worktree other main copy] :as ids}]
     (let [{main-a "a" main-b "b" main-c "c"} (field-ids main)
           {copy-a "a" copy-b "b"}            (field-ids copy)
           full (fn [worktree field-id]
                  (mdb/with-worktree-scope worktree
                    (:values (field-values/get-latest-full-field-values field-id))))]
       (field-values/create-field-values! [{:field_id main-a :type :full :values ["main"]}
                                           {:field_id main-b :type :full :values ["main b"]}
                                           {:field_id main-c :type :full :values ["main c"]}])
       (field-values/create-field-values! [{:field_id copy-a :type :full :values ["copy"]}])
       (testing "without a link the worktree reads the values of the main table"
         (is (= ["main"] (full worktree main-a))))
       (link! ids)
       (testing "linked, it reads the values of the copy under the id of the main Field"
         (is (= ["copy"] (full worktree main-a)))
         (is (= [["main"] ["main"]] (map #(full % main-a) [mdb/default-worktree-id other]))))
       (testing "a column whose copy has no values has none"
         (is (nil? (full worktree main-b))))
       (testing "each row is read once, under one Field"
         (mdb/with-worktree-scope worktree
           (is (= [main-a] (t2/select-fn-vec :field_id :model/FieldValues :field_id [:in [main-a main-b copy-a copy-b]])))))
       (testing "values written in the worktree are stored for the copy, and the main app keeps its own"
         (mdb/with-worktree-scope worktree
           (is (=? [{:field_id main-b :values ["new b"]}]
                   (field-values/create-field-values! [{:field_id main-b :type :full :values ["new b"]}])))
           (is (=? {:field_id main-b :values ["one user"]}
                   (field-values/create-advanced-field-values! {:field_id main-b :type :advanced :hash_key "h"
                                                                :values   ["one user"]}))))
         (is (= ["new b"] (full worktree main-b)))
         (is (= #{["new b"] ["one user"]} (stored-values copy-b)))
         (is (= #{["main b"]} (stored-values main-b))))
       (testing "a scan recorded in the worktree is one of the copy"
         (mdb/with-worktree-scope worktree
           (field-values/record-scans! [main-b] (field-values/scan-time)))
         (let [scanned #(t2/select-one-fn :last_scanned_at :model/FieldValues :field_id % :type :full)]
           (is (nil? (scanned main-b)))
           (is (some? (mdb/with-warehouse-tables (scanned copy-b))))))
       (testing "values deleted in the worktree are those of the copy"
         (mdb/with-worktree-scope worktree
           (field-values/delete-field-values! (field-values/ids-of-fields [main-a main-b])))
         (is (= [nil nil] (map stored-values [copy-a copy-b])))
         (is (= [#{["main"]} #{["main b"]}] (map stored-values [main-a main-b]))))))))

(deftest display-values-in-a-worktree-test
  (testing "a worktree with a mapping of its own shows the display values of the main app, as long as it reads no copy"
    (do-with-tables
     {:main-columns {"a" {}} :copy-columns {"a" {}}}
     (fn [{:keys [db worktree main] :as ids}]
       (let [main-a (get (field-ids main) "a")
             remap  (fn []
                      (mt/with-db (t2/select-one :model/Database :id db)
                        (:lib/internal-remap (lib.metadata/field (mt/metadata-provider) main-a))))]
         (field-values/create-field-values! [{:field_id main-a :type :full :values [1] :human_readable_values ["one"]}])
         (mdb/with-worktree-scope worktree
           (mt/with-temp [:model/Dimension _ {:field_id main-a :type :internal :name "A"}]
             (is (=? {:values [1] :human-readable-values ["one"]} (remap)))
             (link! ids)
             (testing "the values of a copy have none"
               (is (nil? (remap)))))))))))
