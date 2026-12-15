(ns metabase.warehouse-schema.workspace-copies-read-test
  "What each reader gets of Tables and Fields while a remapping links a Table to its copy in a workspace."
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.models.field-user-settings :as field-user-settings]
   [metabase.warehouse-schema.workspace-copy-test-util :as copy.tu :refer [with-copies-known with-copies-read]]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- do-with-tables
  "Call `f` with a map of the ids of Tables and Fields that are edge cases of a copy, by name, before any remapping
  exists. A key that starts with `x-` is a Field of a copy."
  [f]
  (mt/with-temp [:model/Database {db-id :id}         {}
                 ;; a Table with a copy that differs from it
                 :model/Table    {orders :id}        {:db_id db-id, :schema "PUBLIC", :name "ORDERS"
                                                      :estimated_row_count 10}
                 :model/Field    {same :id}          {:table_id          orders, :name "SAME", :base_type :type/Integer
                                                      :database_type     "INT", :semantic_type :type/PK
                                                      :database_position 0, :database_is_pk true}
                 :model/Field    {retyped :id}       {:table_id          orders, :name "RETYPED", :base_type :type/Integer
                                                      :database_type     "INT", :semantic_type :type/Quantity
                                                      :database_position 1, :has_field_values :none
                                                      :fingerprint       {:global {:distinct-count 7}}}
                 :model/Field    {user-set :id}      {:table_id          orders, :name "USER_SET"
                                                      :base_type         :type/Integer, :database_type "INT"
                                                      :database_position 2}
                 :model/Field    {production :id}    {:table_id          orders, :name "PRODUCTION", :base_type :type/Text
                                                      :database_position 3}
                 :model/Field    {json :id}          {:table_id          orders, :name "JSON", :base_type :type/JSON
                                                      :database_position 5}
                 :model/Field    {nested :id}        {:table_id          orders, :name "NESTED", :base_type :type/Text
                                                      :parent_id         json, :database_position 6}
                 ;; the row that a run inserts for a column that only the copy has
                 :model/Field    {copy-only :id}     {:table_id          orders, :name "COPY_ONLY"
                                                      :base_type         :type/Text, :database_type "VARCHAR"
                                                      :database_position 9, :active false}
                 ;; a column whose name the copy has in another case
                 :model/Field    {cased :id}         {:table_id          orders, :name "Cased"
                                                      :base_type         :type/Integer, :database_type "INT"
                                                      :database_position 7}
                 :model/Table    {orders-copy :id}   {:db_id db-id, :schema "WS", :name "PUBLIC__ORDERS"
                                                      :estimated_row_count 3}
                 :model/Field    {x-same :id}        {:table_id          orders-copy, :name "SAME"
                                                      :base_type         :type/Integer, :database_type "INT"
                                                      :database_position 3, :semantic_type :type/Category
                                                      :database_is_pk    false, :has_field_values :list
                                                      :fingerprint       {:global {:distinct-count 3}}}
                 :model/Field    {x-retyped :id}     {:table_id          orders-copy, :name "RETYPED"
                                                      :base_type         :type/Text, :database_type "VARCHAR"
                                                      :database_position 2, :semantic_type :type/Category
                                                      :has_field_values  :list, :database_required true}
                 :model/Field    {x-user-set :id}    {:table_id          orders-copy, :name "USER_SET"
                                                      :base_type         :type/Text, :database_type "VARCHAR"
                                                      :database_position 1, :semantic_type :type/Category
                                                      :has_field_values  :list}
                 ;; the row that a run inserts on the copy for a column that only the target has
                 :model/Field    {x-production :id}  {:table_id          orders-copy, :name "PRODUCTION"
                                                      :base_type         :type/Text, :database_position 8
                                                      :active            false}
                 :model/Field    {x-copy-only :id}   {:table_id          orders-copy, :name "COPY_ONLY"
                                                      :base_type         :type/Text, :database_type "VARCHAR"
                                                      :database_position 0
                                                      :fingerprint       {:global {:distinct-count 5}}}
                 ;; a column of the copy that the target has no row of
                 :model/Field    {x-unstored :id}    {:table_id          orders-copy, :name "UNSTORED"
                                                      :base_type         :type/Text, :database_type "VARCHAR"
                                                      :database_position 5}
                 :model/Field    {x-json :id}        {:table_id          orders-copy, :name "JSON", :base_type :type/JSON
                                                      :database_type     "JSON", :database_position 4}
                 :model/Field    {x-cased :id}       {:table_id          orders-copy, :name "cased"
                                                      :base_type         :type/Text, :database_type "VARCHAR"
                                                      :database_position 6}
                 ;; a Table that only a copy has
                 :model/Table    {new-table :id}     {:db_id db-id, :schema "PUBLIC", :name "NEW", :active false}
                 :model/Field    {new-field :id}     {:table_id      new-table, :name "NEW_FIELD", :base_type :type/Text
                                                      :database_type "VARCHAR", :database_position 0, :active false}
                 :model/Table    {new-copy :id}      {:db_id db-id, :schema "WS", :name "PUBLIC__NEW"}
                 :model/Field    {x-new-field :id}   {:table_id      new-copy, :name "NEW_FIELD", :base_type :type/Text
                                                      :database_type "VARCHAR", :database_position 0}
                 ;; a Table with a remapping that is not linked
                 :model/Table    {unlinked :id}      {:db_id db-id, :schema "PUBLIC", :name "UNLINKED"}
                 :model/Field    {unlinked-field :id} {:table_id unlinked, :name "F", :base_type :type/Text}
                 :model/Field    {unlinked-only :id} {:table_id unlinked, :name "COPY_ONLY", :base_type :type/Text
                                                      :active   false}
                 :model/Table    {unlinked-copy :id} {:db_id db-id, :schema "WS", :name "PUBLIC__UNLINKED", :active false}
                 :model/Field    {x-unlinked :id}    {:table_id unlinked-copy, :name "F", :base_type :type/Integer}
                 :model/Field    {x-unlinked-only :id} {:table_id unlinked-copy, :name "COPY_ONLY"
                                                        :base_type :type/Text}
                 ;; a Table with no remapping
                 :model/Table    {people :id}        {:db_id db-id, :schema "PUBLIC", :name "PEOPLE"}
                 :model/Field    {person :id}        {:table_id people, :name "PERSON", :base_type :type/Text}
                 :model/Field    {retired :id}       {:table_id people, :name "RETIRED", :base_type :type/Text
                                                      :active   false}]
    (f {:database db-id
        :orders   orders, :same same, :retyped retyped, :user-set user-set, :production production
        :json json, :nested nested, :copy-only copy-only, :cased cased
        :orders-copy orders-copy, :x-same x-same, :x-retyped x-retyped, :x-user-set x-user-set
        :x-copy-only x-copy-only, :x-production x-production, :x-unstored x-unstored, :x-json x-json, :x-cased x-cased
        :new-table new-table, :new-field new-field, :new-copy new-copy, :x-new-field x-new-field
        :unlinked unlinked, :unlinked-field unlinked-field, :unlinked-only unlinked-only
        :unlinked-copy unlinked-copy, :x-unlinked x-unlinked, :x-unlinked-only x-unlinked-only
        :people   people, :person person, :retired retired})))

(def ^:private table-keys
  [:orders :orders-copy :new-table :new-copy :unlinked :unlinked-copy :people])

(defn- table-ids [ids]
  (vals (select-keys ids table-keys)))

(defn- field-ids [ids]
  (vals (apply dissoc ids :database table-keys)))

(defn- table [ids k]
  (mdb/with-all-worktrees-scope (t2/select-one :model/Table :id (get ids k))))

(defn- unlinked-remapping!
  "Insert a remapping from the Table `:unlinked` of `ids` to its copy with `columns`, which do not link it."
  [ids columns]
  (t2/insert! :table_remapping (merge {:database_id     (:database ids)
                                       :from_db         "", :from_schema "PUBLIC", :from_table_name "UNLINKED"
                                       :to_db           "", :to_schema "WS", :to_table_name "PUBLIC__UNLINKED"
                                       :created_at      [:now]}
                                      columns)))

(defn- link-copies!
  "Link the Tables of the edge cases `ids` to their copies in the worktree of this thread, and leave the remapping of
  `:unlinked` not linked."
  [ids]
  (copy.tu/link-tables! (table ids :orders) (table ids :orders-copy))
  (copy.tu/link-tables! (table ids :new-table) (table ids :new-copy))
  (unlinked-remapping! ids {}))

(defn- unlink-all!
  "Delete the remappings of the Database of `ids`, in every worktree, and clear the link columns of its Tables and
  Fields, with plain statements."
  [ids]
  (mdb/with-all-worktrees-scope
    (t2/delete! :table_remapping :database_id (:database ids))
    (t2/update! :metabase_table :db_id (:database ids) {:remapping_worktree_id nil, :remapping_target_table_id nil})
    (t2/update! :metabase_field :table_id [:in (table-ids ids)] {:remapping_worktree_id     nil
                                                                 :remapping_target_field_id nil})))

(defn- rows
  "Every column of each row of `model` with one of `ids`, by id, as this thread reads them."
  [model ids]
  (t2/select-pk->fn #(into {} %) model :id [:in ids]))

(defn- tables-and-fields [ids]
  [(rows :model/Table (table-ids ids)) (rows :model/Field (field-ids ids))])

(deftest default-worktree-reads-linked-copies-test
  (with-copies-read
    (do-with-tables
     (fn [{:keys [orders same retyped user-set production json nested copy-only cased orders-copy x-same
                  x-copy-only x-unstored x-cased new-table new-field new-copy x-new-field unlinked unlinked-field
                  unlinked-only unlinked-copy x-unlinked x-unlinked-only people person retired]
           :as   ids}]
       (field-user-settings/upsert-field-user-settings! (t2/select-one :model/Field :id user-set)
                                                        {:semantic_type :type/Score, :has_field_values :search
                                                         :display_name  "Mine"})
       (let [stored (tables-and-fields ids)]
         (link-copies! ids)
         (let [[tables fields] (tables-and-fields ids)]
           (testing "a linked copy has no row, and its target is active as the copy is"
             (is (= {orders true, new-table true, unlinked true, unlinked-copy false, people true}
                    (update-vals tables :active))))
           (testing "a target has the row count of its copy"
             (is (= 3 (:estimated_row_count (tables orders)))))
           (testing "a top-level Field of a target is active when the copy has it, also one that is stored inactive, and
                     a nested one when it was; no Field of a copy is a row"
             (is (= {same true, retyped true, user-set true, production false, json true, nested true
                     copy-only true, cased true, new-field true
                     unlinked-field true, unlinked-only false, x-unlinked true, x-unlinked-only true
                     person true, retired false}
                    (update-vals fields :active))))
           (testing "each Field is a Field of the target"
             (is (= {same orders, retyped orders, user-set orders, production orders, json orders, nested orders
                     copy-only orders, cased orders, new-field new-table}
                    (update-vals (select-keys fields [same retyped user-set production json nested copy-only cased
                                                      new-field])
                                 :table_id))))
           (testing "a column of the copy has the types, the flags and the analysis that it has there"
             (is (=? {:name "SAME", :base_type :type/Integer, :database_position 3, :database_is_pk false
                      :fingerprint {:global {:distinct-count 3}}}
                     (fields same)))
             (is (=? {:base_type :type/Text, :effective_type :type/Text, :database_type "VARCHAR", :database_position 2
                      :database_required true}
                     (fields retyped))))
           (testing "a column whose type is the same keeps its semantic type"
             (is (= :type/PK (:semantic_type (fields same)))))
           (testing "a column whose type changed has the semantic type, the widget and the analysis of the copy"
             (is (=? {:semantic_type :type/Category, :has_field_values :list, :fingerprint nil} (fields retyped))))
           (testing "what a user set wins over the copy"
             (is (=? {:semantic_type :type/Score, :has_field_values :search, :display_name "Mine"
                      :base_type     :type/Text}
                     (fields user-set))))
           (testing "a column that only the copy has is the Field that the target stores inactive, with the position
                     and the analysis of the copy's Field"
             (is (=? {:id copy-only, :table_id orders, :name "COPY_ONLY", :active true, :database_position 0
                      :fingerprint {:global {:distinct-count 5}}}
                     (fields copy-only)))
             (is (not-any? fields [x-copy-only x-new-field])))
           (testing "a column of the copy that the target has no stored Field of is no row"
             (is (not (contains? fields x-unstored))))
           (testing "a column whose name the copy has in another case is the Field of the target, with the name that
                     it has there and the type of the copy"
             (is (=? {:id cased, :name "Cased", :table_id orders, :active true, :base_type :type/Text
                      :database_position 6}
                     (fields cased)))
             (is (not (contains? fields x-cased))))
           (testing "a Table without a linked remapping reads as stored"
             (is (= (select-keys (first stored) [people unlinked unlinked-copy])
                    (select-keys tables [people unlinked unlinked-copy])))
             (let [unlinked-fields [person retired unlinked-field unlinked-only x-unlinked x-unlinked-only]]
               (is (= (select-keys (second stored) unlinked-fields)
                      (select-keys fields unlinked-fields)))))
           (testing "nothing is listed under a linked copy"
             (is (nil? (t2/select-one :model/Table :id orders-copy)))
             (is (= [] (t2/select :model/Field :table_id [:in [orders-copy new-copy]])))
             (is (nil? (t2/select-one :model/Field :id x-same)))
             (is (= #{same retyped user-set production json nested copy-only cased}
                    (t2/select-pks-set :model/Field :table_id orders))))
           (let [copy?    #{orders-copy new-copy}
                 rows-of  (fn [copies?]
                            [(into {} (filter #(= copies? (contains? copy? (key %)))) (first stored))
                             (into {} (filter #(= copies? (contains? copy? (:table_id (val %))))) (second stored))])]
             (testing "the scope of stored rows reads, as stored, the rows that are no part of a linked copy"
               (is (= (rows-of false) (mdb/with-stored-rows-scope (tables-and-fields ids))))
               (is (nil? (mdb/with-stored-rows-scope (t2/select-one-fn :table_id :model/Field :id x-same)))))
             (testing "the scope of the copies of the worktree reads the rows of the linked copies, as stored"
               (is (= (rows-of true) (mdb/with-copy-rows-scope mdb/default-worktree-id (tables-and-fields ids))))
               (is (= orders-copy (mdb/with-copy-rows-scope mdb/default-worktree-id
                                    (t2/select-one-fn :table_id :model/Field :id x-same)))))
             (testing "the scope of the copies of another worktree reads none of them"
               (is (= [{} {}] (mdb/with-copy-rows-scope (inc mdb/default-worktree-id) (tables-and-fields ids)))))
             (testing "and the scope of every worktree reads all of them"
               (is (= stored (mdb/with-all-worktrees-scope (tables-and-fields ids))))))))))))

(deftest rows-read-through-the-models-have-no-link-columns-test
  (testing "the rows that :model/Table and :model/Field read carry none of the columns of a link"
    (when config/ee-available?
      (with-copies-read
        (worktree.tu/with-worktree [worktree-id]
          (do-with-tables
           (fn [ids]
             (let [link-keys #{:remapping_worktree_id :remapping_target_table_id :remapping_target_field_id}
                   read-keys (fn []
                               (into #{}
                                     (comp (mapcat (fn [[model ids]] (t2/select model :id [:in ids])))
                                           (mapcat keys))
                                     {:model/Table (table-ids ids), :model/Field (field-ids ids)}))
                   readers   {"the default worktree"    read-keys
                              "the stored-rows scope"   #(mdb/with-stored-rows-scope (read-keys))
                              "another worktree"        #(mdb/with-worktree-scope worktree-id (read-keys))
                              "every worktree"          #(mdb/with-all-worktrees-scope (read-keys))}]
               (testing "premise: the rows have the columns"
                 (is (= #{:remapping_worktree_id :remapping_target_table_id}
                        (set/intersection link-keys (set (keys (t2/select-one :metabase_table :id (:orders ids)))))))
                 (is (= #{:remapping_worktree_id :remapping_target_field_id}
                        (set/intersection link-keys (set (keys (t2/select-one :metabase_field :id (:same ids))))))))
               (doseq [[what read] readers]
                 (testing (str what ", with no linked remapping")
                   (is (seq (read)))
                   (is (empty? (set/intersection link-keys (read))))))
               (link-copies! ids)
               (testing "premise: the rows of the copy are marked"
                 (is (= mdb/default-worktree-id
                        (mdb/with-all-worktrees-scope
                          (t2/select-one-fn :remapping_worktree_id :metabase_table :id (:orders-copy ids))))))
               (doseq [[what read] readers]
                 (testing (str what ", with a linked remapping")
                   (is (seq (read)))
                   (is (empty? (set/intersection link-keys (read))))))))))))))

(deftest a-field-added-after-the-link-reads-as-stored-test
  (testing "the reads follow the Fields that the link found: a Field that a linked Table gets later reads as stored
            until the next link"
    (with-copies-read
      (do-with-tables
       (fn [{:keys [orders orders-copy] :as ids}]
         (link-copies! ids)
         (mt/with-temp [:model/Field {later :id}   {:table_id orders, :name "LATER", :base_type :type/Text}
                        :model/Field {x-later :id} {:table_id orders-copy, :name "LATER", :base_type :type/Integer}]
           (is (= {later   [orders true :type/Text]
                   x-later [orders-copy true :type/Integer]}
                  (t2/select-pk->fn (juxt :table_id :active :base_type) :model/Field :id [:in [later x-later]])))))))))

(deftest another-worktree-reads-linked-copies-test
  (when config/ee-available?
    (with-copies-read
      (worktree.tu/with-worktree [worktree-id]
        (do-with-tables
         (fn [{:keys [retyped user-set copy-only person orders-copy x-same] :as ids}]
           (link-copies! ids)
           (let [default-reads (tables-and-fields ids)]
             (unlink-all! ids)
             (mdb/with-worktree-scope worktree-id
               (link-copies! ids))
             (testing "a worktree that set nothing reads its copies as the default worktree reads its own"
               (is (= default-reads
                      (mdb/with-worktree-scope worktree-id (tables-and-fields ids)))))
             (testing "and the default worktree reads none of them"
               (is (not= default-reads (tables-and-fields ids)))))
           (mdb/with-worktree-scope worktree-id
             (doseq [id [user-set person copy-only]]
               (field-user-settings/upsert-field-user-settings! (t2/select-one :model/Field :id id)
                                                                {:semantic_type :type/Score, :display_name "Ours"}))
             (let [fields (rows :model/Field (field-ids ids))]
               (testing "its own settings win over the copy"
                 (is (=? {:semantic_type :type/Score, :display_name "Ours", :base_type :type/Text} (fields user-set)))
                 (is (=? {:semantic_type :type/Score, :display_name "Ours", :base_type :type/Text} (fields person))))
               (testing "also on a column that only the copy has, as settings of the Field of the target"
                 (is (=? {:semantic_type :type/Score, :display_name "Ours", :table_id (:orders ids), :active true}
                         (fields copy-only))))
               (testing "and leave the other Fields of the copy alone"
                 (is (=? {:semantic_type :type/Category, :base_type :type/Text} (fields retyped)))))
             (testing "nothing is listed under a linked copy"
               (is (nil? (t2/select-one :model/Table :id orders-copy)))
               (is (nil? (t2/select-one :model/Field :id x-same)))
               (is (= [] (t2/select :model/Field :table_id orders-copy)))))
           (testing "its settings stay in that worktree"
             (is (=? {:semantic_type nil, :display_name "User Set"}
                     (t2/select-one :model/Field :id user-set)))
             (is (=? {:semantic_type nil, :display_name "Copy Only"}
                     (t2/select-one :model/Field :id copy-only))))))))))

(deftest cheaper-reads-return-the-same-rows-test
  (testing "with no linked remapping, each reader gets the same rows with and without the views that show a copy in
            the place of its Table"
    (when config/ee-available?
      (with-copies-read
        (worktree.tu/with-worktree [worktree-id]
          (do-with-tables
           (fn [{:keys [user-set person] :as ids}]
             (doseq [[scope-id type] {mdb/default-worktree-id :type/Score, worktree-id :type/Share}]
               (mdb/with-worktree-scope scope-id
                 (field-user-settings/upsert-field-user-settings! (t2/select-one :model/Field :id user-set)
                                                                  {:semantic_type type, :has_field_values :search})
                 (field-user-settings/upsert-field-user-settings! (t2/select-one :model/Field :id person)
                                                                  {:coercion_strategy :Coercion/ISO8601->DateTime
                                                                   :effective_type    :type/DateTime})))
             (let [;; each in a scope of its own, which reads whether its worktree has copies
                   read-in (fn [scope-id copies?]
                             (with-copies-known copies?
                               (mdb/with-worktree-scope scope-id
                                 (tables-and-fields ids))))]
               (doseq [scope-id [mdb/default-worktree-id worktree-id]]
                 (testing (str "worktree " scope-id)
                   (is (= (read-in scope-id false) (read-in scope-id true)))))
               (testing "also while a remapping holds one of the two Tables"
                 (doseq [[what columns] {"the target" {:from_table_id (:unlinked ids)}
                                         "the copy"   {:to_table_id (:unlinked-copy ids)}}]
                   (testing what
                     (t2/delete! :table_remapping :database_id (:database ids))
                     (unlinked-remapping! ids columns)
                     (doseq [scope-id [mdb/default-worktree-id worktree-id]]
                       (testing (str "worktree " scope-id)
                         (is (= (read-in scope-id false) (read-in scope-id true))))))))))))))))

(deftest link-in-a-transaction-test
  (with-copies-read
    (do-with-tables
     (fn [{:keys [new-table] :as ids}]
       (let [active? #(t2/select-one-fn :active :model/Table :id new-table)]
         (testing "the next statement of the transaction that links a remapping reads the copy"
           (t2/with-transaction [_conn nil {:rollback-only true}]
             (link-copies! ids)
             (is (true? (active?)))))
         (testing "after a rollback the Table reads as stored"
           (is (false? (active?)))))))))

(deftest updates-write-the-stored-row-test
  (testing "a change to the value that the copy shows is written to the stored row, which has another value"
    (with-copies-read
      (do-with-tables
       (fn [{:keys [retyped] :as ids}]
         (link-copies! ids)
         (is (= :type/Category (t2/select-one-fn :semantic_type :model/Field :id retyped)))
         (field/update-fields! [{:id retyped, :semantic_type :type/Category}])
         (is (= :type/Category (mdb/with-stored-rows-scope
                                 (t2/select-one-fn :semantic_type :model/Field :id retyped)))))))))
