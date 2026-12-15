(ns metabase-enterprise.workspaces.copy-per-worktree-test
  "Several worktrees, each with copies of its own: which copy of a target each reader gets, by the rule that a reader
  in worktree W follows the copies of W alone, in every Database, and gets the stored row where W has no copy."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase-enterprise.workspaces.table-copy-test-util :as copy.tu]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.worktree :as mdb.worktree]
   [metabase.funnysql.core :as funnysql]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.parameters.field-values :as params.field-values]
   [metabase.query-processor :as qp]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.warehouse-schema.workspace-copy-test-util :refer [with-copies-known with-copies-read]]
   [metabase.workspaces.core :as workspaces]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- remap-and-link!
  "In the worktree with `worktree-id`, insert the TableRemapping of `target` and link it to `copy`, two Tables of one
  Database, and return its id."
  [worktree-id target copy]
  (mdb/with-worktree-scope worktree-id
    (table-remapping/upsert-table-remapping! (:db_id target)
                                             {:schema (:schema target) :table (:name target)}
                                             {:schema (:schema copy) :table (:name copy)})
    (u/prog1 (t2/select-one-pk :model/TableRemapping :database_id (:db_id target) :from_table_name (:name target))
      (table-remapping/link-table-remappings! [{:id <>, :from_table_id (:id target), :to_table_id (:id copy)}]))))

(defn- do-with-copies!
  "Call `f` with a map of the ids of worktrees, Databases, Tables and Fields of copies in several worktrees, linked by
  the write functions:

  - Database A: `:orders`, which worktree 2 and worktree 3 each have a different copy of, and `:people`, which the
    default worktree has a copy of;
  - Database B: `:items`, which the default worktree has a copy of.

  Worktrees 2 and 3 have a remapping in A and none in B. Worktree 4 has no remapping. The default worktree has copies
  while it has a remapping, as in workspace mode. A key that starts with `x` is a row of a copy."
  [f]
  (with-copies-read
    (mt/with-temp [:model/RemoteSyncWorktree {w2 :id}       {:branch "w2"}
                   :model/RemoteSyncWorktree {w3 :id}       {:branch "w3"}
                   :model/RemoteSyncWorktree {w4 :id}       {:branch "w4"}
                   :model/Database           {a :id}        {}
                   :model/Database           {b :id}        {}
                   :model/Table              orders         {:db_id a, :schema "PUBLIC", :name "ORDERS"
                                                             :estimated_row_count 10}
                   :model/Field              {id :id}       {:table_id (:id orders), :name "ID", :base_type :type/Integer}
                   :model/Field              {total :id}    {:table_id (:id orders), :name "TOTAL"
                                                             :base_type :type/Integer}
                   :model/Field              {note :id}     {:table_id (:id orders), :name "NOTE", :base_type :type/Text}
                   ;; what a run inserts for the column that only the copy of worktree 2 has
                   :model/Field              {extra :id}    {:table_id (:id orders), :name "EXTRA"
                                                             :base_type :type/Text, :active false}
                   ;; worktree 2: a column more
                   :model/Table              copy2          {:db_id a, :schema "WS2", :name "ORDERS"
                                                             :estimated_row_count 2}
                   :model/Field              {x2-id :id}    {:table_id (:id copy2), :name "ID", :base_type :type/Integer}
                   :model/Field              {x2-total :id} {:table_id (:id copy2), :name "TOTAL"
                                                             :base_type :type/Integer}
                   :model/Field              {x2-note :id}  {:table_id (:id copy2), :name "NOTE", :base_type :type/Text}
                   :model/Field              {x2-extra :id} {:table_id (:id copy2), :name "EXTRA", :base_type :type/Text}
                   ;; worktree 3: a column less, which a run inserts inactive, and a changed type
                   :model/Table              copy3          {:db_id a, :schema "WS3", :name "ORDERS"
                                                             :estimated_row_count 3}
                   :model/Field              {x3-id :id}    {:table_id (:id copy3), :name "ID", :base_type :type/Integer}
                   :model/Field              {x3-total :id} {:table_id (:id copy3), :name "TOTAL", :base_type :type/Text}
                   :model/Field              {x3-note :id}  {:table_id (:id copy3), :name "NOTE", :base_type :type/Text
                                                             :active false}
                   :model/Table              people         {:db_id a, :schema "PUBLIC", :name "PEOPLE"
                                                             :estimated_row_count 20}
                   :model/Field              {name-f :id}   {:table_id (:id people), :name "NAME", :base_type :type/Text}
                   :model/Table              copy1p         {:db_id a, :schema "WS1", :name "PEOPLE"
                                                             :estimated_row_count 5}
                   :model/Field              {x1-name :id}  {:table_id (:id copy1p), :name "NAME"
                                                             :base_type :type/Integer}
                   :model/Table              items          {:db_id b, :schema "PUBLIC", :name "ITEMS"
                                                             :estimated_row_count 30}
                   :model/Field              {sku :id}      {:table_id (:id items), :name "SKU", :base_type :type/Text}
                   :model/Table              copy1i         {:db_id b, :schema "WS1", :name "ITEMS"
                                                             :estimated_row_count 6}
                   :model/Field              {x1-sku :id}   {:table_id (:id copy1i), :name "SKU"
                                                             :base_type :type/Integer}]
      (let [stored #(mdb/with-stored-rows-scope (t2/select-one :model/Table :id (:id %)))
            r2     (remap-and-link! w2 (stored orders) (stored copy2))
            r3     (remap-and-link! w3 (stored orders) (stored copy3))
            r1p    (remap-and-link! mdb/default-worktree-id (stored people) (stored copy1p))
            r1i    (remap-and-link! mdb/default-worktree-id (stored items) (stored copy1i))]
        (f {:w2 w2, :w3 w3, :w4 w4, :a a, :b b
            :orders (:id orders), :id id, :total total, :note note, :extra extra
            :copy2 (:id copy2), :x2-id x2-id, :x2-total x2-total, :x2-note x2-note, :x2-extra x2-extra
            :copy3 (:id copy3), :x3-id x3-id, :x3-total x3-total, :x3-note x3-note
            :people (:id people), :name name-f, :copy1p (:id copy1p), :x1-name x1-name
            :items (:id items), :sku sku, :copy1i (:id copy1i), :x1-sku x1-sku
            :r2 r2, :r3 r3, :r1p r1p, :r1i r1i})))))

(defn- in-worktree
  "Call `thunk` in the worktree with `worktree-id`."
  [worktree-id thunk]
  (mdb/do-with-worktree-scope {:type :worktree :worktree-id worktree-id} thunk))

(defn- table
  "The Table with `table-id`, as `[active estimated-row-count]`, as this thread reads it, or nil."
  [table-id]
  (some-> (t2/select-one :model/Table :id table-id) ((juxt :active :estimated_row_count))))

(defn- fields
  "The Fields of the Table with `table-id`, as `{name [id base-type active]}`, as this thread reads them."
  [table-id]
  (t2/select-fn->fn :name (juxt :id :base_type :active) :model/Field :table_id table-id))

(defn- copy-rows
  "The rows of copies among `ids` that this thread reads: Tables by id, and Fields by id and by Table."
  [{:keys [copy2 copy3 copy1p copy1i x2-id x2-total x2-note x2-extra x3-id x3-total x3-note x1-name x1-sku]}]
  (let [tables [copy2 copy3 copy1p copy1i]]
    {:tables         (set (t2/select-pks-set :model/Table :id [:in tables]))
     :fields         (set (t2/select-pks-set :model/Field :id [:in [x2-id x2-total x2-note x2-extra x3-id x3-total
                                                                    x3-note x1-name x1-sku]]))
     :fields-of-copy (set (t2/select-pks-set :model/Field :table_id [:in tables]))}))

(defn- stored-links
  "The link columns of the Table with `table-id`, as stored, as `[remapping-worktree-id remapping-target-table-id]`."
  [table-id]
  (mdb/with-all-worktrees-scope
    (t2/select-fn-vec (juxt :remapping_worktree_id :remapping_target_table_id) :metabase_table :id table-id)))

(deftest each-worktree-reads-its-own-copy-test
  (do-with-copies!
   (fn [{:keys [w2 w3 w4 a b orders id total note extra people name items sku] :as ids}]
     (let [stored-orders {"ID" [id :type/Integer true], "TOTAL" [total :type/Integer true]
                          "NOTE" [note :type/Text true], "EXTRA" [extra :type/Text false]}
           default-copy  {:people [true 5], :name {"NAME" [name :type/Integer true]}
                          :items  [true 6], :sku {"SKU" [sku :type/Integer true]}}
           ;; PEOPLE and ITEMS as stored: what a worktree with no copy of them reads
           stored-rest   {:people [true 20], :name {"NAME" [name :type/Text true]}
                          :items  [true 30], :sku {"SKU" [sku :type/Text true]}}
           reads         (fn []
                           {:orders [(table orders) (fields orders)]
                            :people (table people), :name (fields people)
                            :items  (table items), :sku (fields items)})]
       (testing "worktree 2 reads its copy, with a column more, under the target's ids"
         (is (= [[true 2] (assoc stored-orders "EXTRA" [extra :type/Text true])]
                (:orders (in-worktree w2 reads)))))
       (testing "worktree 3 reads its copy, with a column less and a changed type"
         (is (= [[true 3] (assoc stored-orders
                                 "TOTAL" [total :type/Text true]
                                 "NOTE" [note :type/Text false])]
                (:orders (in-worktree w3 reads)))))
       (testing "a worktree reads the stored rows of a table that only the default worktree has a copy of,"
         (doseq [worktree-id [w2 w3 w4]]
           (testing (str "worktree " worktree-id)
             (testing "in the Database of its own remapping"
               (is (= (select-keys stored-rest [:people :name])
                      (select-keys (in-worktree worktree-id reads) [:people :name]))))
             (testing "and in a Database in which it has no remapping"
               (is (= (select-keys stored-rest [:items :sku])
                      (select-keys (in-worktree worktree-id reads) [:items :sku])))))))
       (testing "the default worktree reads the stored rows of ORDERS, which it has no copy of, and its own copies"
         (is (= (merge default-copy {:orders [[true 10] stored-orders]})
                (reads))))
       (testing "a worktree with no remapping reads the stored rows"
         (is (= (merge stored-rest {:orders [[true 10] stored-orders]})
                (in-worktree w4 reads))))
       (testing "no reader gets a row of a copy as a row of its own, also not by id"
         (doseq [worktree-id [mdb/default-worktree-id w2 w3 w4]]
           (testing (str "worktree " worktree-id)
             (is (= {:tables #{}, :fields #{}, :fields-of-copy #{}}
                    (in-worktree worktree-id #(copy-rows ids))))
             (is (= #{orders people} (in-worktree worktree-id #(t2/select-pks-set :model/Table :db_id a))))
             (is (= #{items} (in-worktree worktree-id #(t2/select-pks-set :model/Table :db_id b)))))))
       (testing "the scope of stored rows reads no row of a copy"
         (is (= {:tables #{}, :fields #{}, :fields-of-copy #{}} (mdb/with-stored-rows-scope (copy-rows ids))))
         (is (= #{orders people} (mdb/with-stored-rows-scope (t2/select-pks-set :model/Table :db_id a)))))
       (testing "the scope of the copies of a worktree reads the rows of its copies, as Tables of their own"
         (is (= {mdb/default-worktree-id #{(:copy1p ids) (:copy1i ids)}, w2 #{(:copy2 ids)}, w3 #{(:copy3 ids)}, w4 #{}}
                (into {}
                      (map (fn [worktree-id]
                             [worktree-id (:tables (mdb/with-copy-rows-scope worktree-id (copy-rows ids)))]))
                      [mdb/default-worktree-id w2 w3 w4]))))
       (testing "premise: the scope of every worktree reads them all"
         (is (= 4 (count (:tables (mdb/with-all-worktrees-scope (copy-rows ids)))))))))))

(deftest a-worktree-has-one-copy-of-a-target-test
  (do-with-copies!
   (fn [{:keys [w2 a orders id]}]
     (mt/with-temp [:model/Table {other :id}   {:db_id a, :schema "WS2B", :name "ORDERS"}
                    :model/Field {x-other :id} {:table_id other, :name "ID", :base_type :type/Integer}]
       ;; in the scope of every worktree, which alone writes the link columns of a row
       (mdb/with-all-worktrees-scope
         ;; each failed statement in a savepoint of its own, since PostgreSQL aborts the transaction otherwise
         (testing "the unique keys refuse a second copy of a target in one worktree"
           (is (thrown? Exception (t2/with-transaction [_conn]
                                    (t2/update! :metabase_table :id other {:remapping_worktree_id     w2
                                                                           :remapping_target_table_id orders}))))
           (is (thrown? Exception (t2/with-transaction [_conn]
                                    (t2/update! :metabase_field :id x-other {:remapping_worktree_id     w2
                                                                             :remapping_target_field_id id})))))
         (testing "and take one of another worktree, so the scope accepts the write of these columns"
           (t2/update! :metabase_table :id other {:remapping_worktree_id     mdb/default-worktree-id
                                                  :remapping_target_table_id orders})
           (is (= [[mdb/default-worktree-id orders]] (stored-links other)))))))))

(deftest a-deleted-remapping-changes-only-its-worktree-test
  (do-with-copies!
   (fn [{:keys [w2 w3 a orders]}]
     (let [reads    #(vector (table orders) (fields orders))
           before-3 (in-worktree w3 reads)
           before-1 (reads)]
       (mdb/with-worktree-scope w2
         (table-remapping/delete-table-remappings-of-database! a))
       (testing "worktree 2 reads the stored rows, as it has no linked copy"
         (is (= before-1 (in-worktree w2 reads))))
       (testing "worktree 3 and the default worktree read as before"
         (is (= before-3 (in-worktree w3 reads)))
         (is (= before-1 (reads))))))))

(deftest a-deleted-target-leaves-its-copy-hidden-test
  (do-with-copies!
   (fn [{:keys [w4 a people copy1p x1-name]}]
     (t2/delete! :metabase_field :table_id people)
     (t2/delete! :metabase_table :id people)
     (testing "premise: the remapping is no longer linked, and the copy keeps the id of the deleted target"
       (is (= [nil] (t2/select-fn-vec :from_table_id :table_remapping :to_table_id copy1p)))
       (is (= [[mdb/default-worktree-id people]] (stored-links copy1p))))
     (doseq [worktree-id [mdb/default-worktree-id w4]]
       (testing (str "worktree " worktree-id)
         (in-worktree worktree-id
                      (fn []
                        (is (nil? (t2/select-one :model/Table :id copy1p)))
                        (is (nil? (t2/select-one :model/Field :id x1-name)))
                        (is (not (contains? (t2/select-pks-set :model/Table :db_id a) copy1p))))))))))

(deftest a-deleted-target-leaves-the-only-copy-hidden-test
  (testing "when the only linked remapping loses its target, a new scope still hides the copy"
    (with-copies-read
      (mt/with-temp [:model/Database {db :id}     {}
                     :model/Table    target       {:db_id db, :schema "PUBLIC", :name "LONE"}
                     :model/Table    copy         {:db_id db, :schema "WS1", :name "LONE"}
                     :model/Field    {x-col :id}  {:table_id (:id copy), :name "C", :base_type :type/Text}]
        (remap-and-link! mdb/default-worktree-id target copy)
        (t2/delete! :metabase_table :id (:id target))
        (mdb/with-default-worktree-scope
          (is (nil? (t2/select-one :model/Table :id (:id copy))))
          (is (nil? (t2/select-one :model/Field :id x-col))))))))

(deftest copies-of-two-worktrees-of-one-target-give-one-row-each-test
  (testing "when the default worktree and worktree 2 each have a copy of a target, each reader gets one row for it"
    (do-with-copies!
     (fn [{:keys [w2 w3 w4 b items sku]}]
       (mt/with-temp [:model/Table x2-items     {:db_id b, :schema "WS2", :name "ITEMS", :estimated_row_count 7}
                      :model/Field {x2-sku :id} {:table_id (:id x2-items), :name "SKU", :base_type :type/Float}]
         (remap-and-link! w2
                          (mdb/with-stored-rows-scope (t2/select-one :model/Table :id items))
                          (mdb/with-stored-rows-scope (t2/select-one :model/Table :id (:id x2-items))))
         (testing "premise: the Field of the copy of worktree 2 names the Field of the target"
           (is (= [[w2 sku]] (mdb/with-all-worktrees-scope
                               (t2/select-fn-vec (juxt :remapping_worktree_id :remapping_target_field_id)
                                                 :metabase_field :id x2-sku)))))
         (let [reads (fn []
                       [(t2/select-fn-vec (juxt :id :estimated_row_count) :model/Table :db_id b)
                        (t2/select-fn-vec (juxt :id :base_type) :model/Field :table_id items)])]
           (testing "worktree 2, from its own copy"
             (is (= [[[items 7]] [[sku :type/Float]]] (in-worktree w2 reads))))
           (testing "the default worktree, from its own"
             (is (= [[[items 6]] [[sku :type/Integer]]] (reads))))
           (testing "a worktree with no copy of the target, from the stored row"
             (is (= [[[items 30]] [[sku :type/Text]]] (in-worktree w3 reads)))
             (is (= [[[items 30]] [[sku :type/Text]]] (in-worktree w4 reads))))))))))

(deftest a-worktree-has-copies-while-it-has-a-remapping-test
  (testing "a worktree has copies while it has a remapping, and the default worktree only in workspace mode, in which
            it has a workspace"
    (mt/with-temp [:model/RemoteSyncWorktree {w :id}     {:branch "with-remapping"}
                   :model/RemoteSyncWorktree {none :id}  {:branch "without-remapping"}
                   :model/Database           {db :id}    {}]
      (let [remap! (fn [worktree-id]
                     (mdb/with-all-worktrees-scope
                       (t2/insert! :table_remapping {:worktree_id     worktree-id
                                                     :database_id     db
                                                     :from_db         ""
                                                     :from_schema     "PUBLIC"
                                                     :from_table_name "SALES"
                                                     :to_db           ""
                                                     :to_schema       "WS"
                                                     :to_table_name   "SALES"
                                                     :created_at      [:now]})))
            copies? (fn [worktree-id] (mdb/with-worktree-scope worktree-id (mdb/read-copies? worktree-id)))]
        (remap! w)
        (remap! mdb/default-worktree-id)
        (is (true? (copies? w)))
        (is (false? (copies? none)))
        (testing "the default worktree"
          (is (false? (copies? mdb/default-worktree-id)))
          (mt/with-dynamic-fn-redefs [workspaces/workspace-mode? (constantly true)]
            (is (true? (copies? mdb/default-worktree-id)))))))))

;;; ------------------------------------------------- Several nodes --------------------------------------------------

(defn- write-copy-as-another-node!
  "Insert, with plain statements on the tables and no call that tells this process, a linked remapping of the worktree
  with `worktree-id` from `target` to a copy, and the Table and Field rows of the copy, as another node of the instance
  does. The copy has 2 rows and its column `field-name` is a Float. Returns the ids of the remapping and of the copy."
  [worktree-id target field-name]
  (mdb/with-all-worktrees-scope
    (let [copy-id (t2/insert-returning-pk! :metabase_table {:db_id                     (:db_id target)
                                                            :schema                    (:schema target)
                                                            :name                      (:name target)
                                                            :display_name              (:name target)
                                                            :active                    true
                                                            :estimated_row_count       2
                                                            :remapping_worktree_id     worktree-id
                                                            :remapping_target_table_id (:id target)
                                                            :created_at                [:now]
                                                            :updated_at                [:now]})
          target-field (t2/select-one :metabase_field :table_id (:id target) :name field-name)]
      (t2/insert! :metabase_field {:table_id                  copy-id
                                   :name                      field-name
                                   :display_name              field-name
                                   :base_type                 "type/Float"
                                   :database_type             "DOUBLE"
                                   :active                    true
                                   :remapping_worktree_id     worktree-id
                                   :remapping_target_field_id (:id target-field)
                                   :created_at                [:now]
                                   :updated_at                [:now]})
      {:remapping (t2/insert-returning-pk! :table_remapping {:worktree_id     worktree-id
                                                             :database_id     (:db_id target)
                                                             :from_db         ""
                                                             :from_schema     (:schema target)
                                                             :from_table_name (:name target)
                                                             :to_db           ""
                                                             :to_schema       "WS"
                                                             :to_table_name   (:name target)
                                                             :from_table_id   (:id target)
                                                             :to_table_id     copy-id
                                                             :synced_at       [:now]
                                                             :created_at      [:now]})
       :copy      copy-id})))

(defn- delete-copy-as-another-node!
  "Delete, with plain statements on the tables, the remapping and the copy rows that [[write-copy-as-another-node!]]
  wrote."
  [{:keys [remapping copy]}]
  (mdb/with-all-worktrees-scope
    (t2/delete! :table_remapping :id remapping)
    (t2/delete! :metabase_field :table_id copy)
    (t2/delete! :metabase_table :id copy)))

(deftest a-scope-reads-what-another-node-wrote-test
  (testing "a new scope reads the copies and remappings as the app DB holds them, also when another node wrote them"
    (mt/with-temp [:model/RemoteSyncWorktree {w :id}       {:branch "another-node"}
                   :model/Database           {db :id}      {}
                   :model/Table              target        {:db_id db, :schema "PUBLIC", :name "SALES"
                                                            :estimated_row_count 10}
                   :model/Field              {amount :id}  {:table_id (:id target), :name "AMOUNT"
                                                            :base_type :type/Integer}]
      (let [reads (fn []
                    (in-worktree w (fn []
                                     [(t2/select-one-fn :estimated_row_count :model/Table :id (:id target))
                                      (t2/select-one-fn :base_type :model/Field :id amount)])))]
        (testing "premise: the worktree reads the stored rows"
          (is (= [10 :type/Integer] (reads))))
        (let [written (write-copy-as-another-node! w target "AMOUNT")]
          (try
            (testing "the next scope reads the copy that another node linked"
              (is (= [2 :type/Float] (reads))))
            (testing "the default worktree reads the stored rows"
              (is (= [10 :type/Integer]
                     [(t2/select-one-fn :estimated_row_count :model/Table :id (:id target))
                      (t2/select-one-fn :base_type :model/Field :id amount)])))
            (finally
              (delete-copy-as-another-node! written))))
        (testing "the next scope reads the stored rows again after another node deleted the copy"
          (is (= [10 :type/Integer] (reads))))))))

(deftest a-scope-reads-its-own-writes-test
  (testing "in a transaction, a scope that read no copy reads the copy that it links"
    (mt/with-temp [:model/RemoteSyncWorktree {w :id}      {:branch "own-writes"}
                   :model/Database           {db :id}     {}
                   :model/Table              target       {:db_id db, :schema "PUBLIC", :name "SALES"
                                                           :estimated_row_count 10}
                   :model/Table              copy         {:db_id db, :schema "WS", :name "SALES"
                                                           :estimated_row_count 2}]
      (let [row-count #(t2/select-one-fn :estimated_row_count :model/Table :id (:id target))]
        (mdb/with-worktree-scope w
          (t2/with-transaction [_conn nil {:rollback-only true}]
            (testing "premise: before the link, the scope reads the stored row"
              (is (= 10 (row-count))))
            (remap-and-link! w
                             (mdb/with-stored-rows-scope (t2/select-one :model/Table :id (:id target)))
                             (mdb/with-stored-rows-scope (t2/select-one :model/Table :id (:id copy))))
            (testing "after the link, the same scope reads the copy"
              (is (= 2 (row-count))))
            (table-remapping/delete-all-table-remappings!)
            (testing "after the delete, the same scope reads the stored row again"
              (is (= 10 (row-count))))))))))

(deftest the-copies-fact-costs-one-statement-for-a-scope-test
  (testing "whether a worktree has copies costs at most one app DB statement for a scope, none in the scope of every
            worktree, and none for a scope that reads no Table or Field"
    (do-with-copies!
     (fn [{:keys [w2 orders id]}]
       (let [count-in (fn [scope-fn reads]
                        (t2/with-call-count [call-count]
                          (scope-fn reads)
                          (call-count)))
             w2-scope #(in-worktree w2 %)
             all      #(mdb/with-all-worktrees-scope (%))
             ;; the reads, the second one in a nested scope of the worktree of the thread, if it works in one
             metadata (fn []
                        (t2/select-one :model/Table :id orders)
                        (if-let [worktree-id (mdb/worktree-id)]
                          (mdb/with-worktree-scope worktree-id
                            (t2/select :model/Field :table_id orders))
                          (t2/select :model/Field :table_id orders))
                        (t2/select-one :model/Field :id id))
             other    #(t2/select-one :model/User :id (mt/user->id :rasta))]
         (testing "premise: worktree 2 reads its copy"
           (is (= 2 (in-worktree w2 #(t2/select-one-fn :estimated_row_count :model/Table :id orders)))))
         (testing "three reads of Tables and Fields, one of them in a nested scope of the same worktree, cost one
                   statement more than in the scope of every worktree"
           (is (= (inc (count-in all metadata)) (count-in w2-scope metadata))))
         (testing "reads of no Table or Field cost none more"
           (is (= (count-in all other) (count-in w2-scope other)))))))))

;;; ------------------------------------- Worktree 1 of a production instance --------------------------------------

(defn- remap-venues-to-categories!
  "In the worktree with `worktree-id`, record a remapping of the test data table VENUES to CATEGORIES that is not linked
  yet, as a run does before it syncs its copy."
  [worktree-id]
  (mdb/with-worktree-scope worktree-id
    (table-remapping/upsert-table-remapping! (mt/id)
                                             {:db "" :schema "PUBLIC" :table "VENUES"}
                                             {:db "" :schema "PUBLIC" :table "CATEGORIES"})))

(defn- delete-test-data-remappings!
  "Delete the remappings of the test data Database in the worktree with `worktree-id`."
  [worktree-id]
  (mdb/with-worktree-scope worktree-id
    (table-remapping/delete-table-remappings-of-database! (mt/id))))

(defn- first-venue-names
  "The first three names of VENUES that a query of this thread reads, in order."
  []
  (let [mp         (mt/metadata-provider)
        venue-name (lib.metadata/field mp (mt/id :venues :name))]
    (->> (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
             (lib/with-fields [venue-name])
             (lib/order-by venue-name)
             (lib/limit 3))
         qp/process-query
         mt/rows
         (mapv first))))

(def ^:private venue-names ["20th Century Cafe" "25°" "33 Taps"])

(def ^:private category-names ["African" "American" "Artisan"])

(deftest field-values-read-through-an-unlinked-remapping-stay-in-their-worktree-test
  (testing "the values of a Field that a side worktree reads through a remapping that is not linked yet are not the
            values that a user of worktree 1 gets"
    (mt/with-premium-features #{:workspaces :transforms-basic :remote-sync}
      (mt/test-helpers-set-global-values!
        (mt/with-temp [:model/RemoteSyncWorktree {w :id} {:branch (mt/random-name)}]
          (mdb/with-worktree-scope w (remote-sync/ensure-built-ins!))
          (let [field-id (mt/id :venues :name)
                saved    (t2/select :model/FieldValues :field_id field-id)
                values   (fn [user & args]
                           (->> (apply mt/user-http-request user :get 200 (str "field/" field-id "/values") args)
                                :values
                                (take 3)
                                (mapv first)))]
            (try
              (testing "control: worktree 1 gets the names of the venues"
                (is (= venue-names (values :rasta))))
              (remap-venues-to-categories! w)
              (testing "premise: the side worktree reads the remapped table"
                (is (= category-names (mt/with-current-user (mt/user->id :crowberto)
                                        (mdb/with-worktree-scope w (first-venue-names)))))
                (is (= venue-names (first-venue-names))))
              (t2/delete! :model/FieldValues :field_id field-id)
              (values :crowberto {:request-options {:headers {"x-metabase-worktree-id" (str w)}}})
              (testing "worktree 1 still gets the names of the venues"
                (is (= venue-names (values :rasta))))
              (finally
                (delete-test-data-remappings! w)
                (t2/delete! :model/FieldValues :field_id field-id)
                (t2/insert! :model/FieldValues (map #(dissoc % :id) saved))))))))))

(deftest linked-filter-values-read-through-an-unlinked-remapping-stay-in-their-worktree-test
  (testing "the linked-filter values of a Field that a side worktree reads through a remapping that is not linked yet
            are not the values that a user of worktree 1 gets with the same constraints"
    (mt/with-premium-features #{:workspaces :transforms-basic :remote-sync}
      (mt/test-helpers-set-global-values!
        (mt/with-temp [:model/RemoteSyncWorktree {w :id} {:branch (mt/random-name)}]
          (mdb/with-worktree-scope w (remote-sync/ensure-built-ins!))
          (let [field-id    (mt/id :venues :name)
                constraints [{:field-id (mt/id :venues :id) :op :< :value 1000}]
                values      #(->> (params.field-values/get-or-create-linked-filter-field-values!
                                   (t2/select-one :model/Field :id field-id) constraints)
                                  :values
                                  (map first)
                                  sort
                                  (take 3)
                                  vec)]
            (try
              (t2/delete! :model/FieldValues :field_id field-id :type :advanced)
              (remap-venues-to-categories! w)
              (testing "premise: the side worktree reads the remapped table"
                (is (= category-names (mt/with-current-user (mt/user->id :crowberto)
                                        (mdb/with-worktree-scope w (values))))))
              (testing "worktree 1 gets the names of the venues"
                (is (= venue-names (mt/with-current-user (mt/user->id :rasta)
                                     (values)))))
              (finally
                (delete-test-data-remappings! w)
                (t2/delete! :model/FieldValues :field_id field-id :type :advanced)))))))))

(deftest worktree-1-queries-cost-the-same-when-a-side-worktree-has-a-remapping-test
  (testing "outside workspace mode, a query of worktree 1 runs as many app DB statements on a Database that a side
            worktree has remapped as before the remapping"
    (mt/with-premium-features #{:workspaces}
      (mt/with-temp-env-var-value! [mb-workspaces-enabled "false"]
        (mt/with-temp [:model/RemoteSyncWorktree {w :id} {:branch (mt/random-name)}]
          (let [statements #(mdb/with-worktree-scope mdb/default-worktree-id
                              (copy.tu/statement-count
                               (fn [] (qp/process-query (mt/native-query {:query "SELECT 1"})))))
                before     (statements)]
            (try
              (remap-venues-to-categories! w)
              (testing "premise: the side worktree reads the remapped table"
                (is (= category-names (mdb/with-worktree-scope w (first-venue-names)))))
              (is (= before (statements)))
              (finally
                (delete-test-data-remappings! w)))))))))

;;; ------------------------------------------- Form of the generated SQL -------------------------------------------

(defn- compiled
  "The SQL with which a reader in the worktree with `worktree-id` reads `model` while that worktree has copies,
  lower-cased and without quotes."
  [worktree-id model]
  (with-copies-known true
    (mdb/with-worktree-scope worktree-id
      (-> (funnysql/format (mdb.worktree/sandbox-worktree-query {:select [:*]
                                                                 :from   [(t2/table-name model)]
                                                                 :where  [:= :id 1]})
                           (mdb/db-type))
          first
          u/lower-case-en
          (str/replace #"[\"`]" "")))))

(deftest copy-worktree-condition-form-test
  (testing "every reader reads the copies of its own worktree, through the view of the copies and one filter on its
            worktree, with which the view joins a target to the copy on the whole unique key of the copies:"
    (doseq [worktree-id          [mdb/default-worktree-id 7]
            [model table view]   [[:model/Table "metabase_table" "v_worktree_table_copies"]
                                  [:model/Field "metabase_field" "v_worktree_field_copies"]]]
      (testing (str "worktree " worktree-id " " model)
        (is (= (str "select * from " view " as " table " where (id = 1) and (" table ".worktree_id = " worktree-id ")")
               (compiled worktree-id model)))))))
