(ns metabase.warehouse-schema.models.table-workspace-copy-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.app-db.connection :as mdb.connection]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.worktree :as mdb.worktree]
   [metabase.config.core :as config]
   [metabase.events.core :as events]
   [metabase.events.impl :as events.impl]
   [metabase.events.test-util :as events.tu]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.warehouse-schema.db :as warehouse-schema.db]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.models.field-user-settings :as field-user-settings]
   [metabase.warehouse-schema.models.table-workspace-copy :as table-workspace-copy]
   [metabase.warehouse-schema.workspace-copy-test-util :as copy.tu :refer [with-copy-worktrees]]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- do-with-copied-tables
  "Call `f` with a map of the ids of Tables and Fields that are edge cases of a copy, by name, before any record of the
  copy exists."
  [f]
  (mt/with-temp [:model/Database {db-id :id}       {}
                 ;; a Table with a copy that differs from it
                 :model/Table    {orders :id}      {:db_id db-id, :name "ORDERS"}
                 :model/Field    {same :id}        {:table_id          orders, :name "SAME", :base_type :type/Integer
                                                    :database_type     "INT", :semantic_type :type/PK
                                                    :database_position 0, :database_is_pk true}
                 :model/Field    {retyped :id}     {:table_id          orders, :name "RETYPED", :base_type :type/Integer
                                                    :database_type     "INT", :semantic_type :type/Quantity
                                                    :database_position 1, :has_field_values :none
                                                    :fingerprint       {:global {:distinct-count 7}}}
                 :model/Field    {user-set :id}    {:table_id          orders, :name "USER_SET"
                                                    :base_type         :type/Integer, :database_type "INT"
                                                    :database_position 2}
                 :model/Field    {production :id}  {:table_id          orders, :name "PRODUCTION", :base_type :type/Text
                                                    :database_position 3}
                 :model/Field    {copy-only :id}   {:table_id          orders, :name "COPY_ONLY", :base_type :type/Text
                                                    :database_position 4, :active false}
                 :model/Field    {json :id}        {:table_id          orders, :name "JSON", :base_type :type/JSON
                                                    :database_position 5}
                 :model/Field    {nested :id}      {:table_id          orders, :name "NESTED", :base_type :type/Text
                                                    :parent_id         json, :database_position 6}
                 ;; a Table that only a copy has
                 :model/Table    {new-table :id}   {:db_id db-id, :name "NEW", :active false}
                 :model/Field    {new-field :id}   {:table_id new-table, :name "NEW_FIELD", :base_type :type/Text
                                                    :active   false}
                 ;; a Table with no copy
                 :model/Table    {people :id}      {:db_id db-id, :name "PEOPLE"}
                 :model/Field    {person :id}      {:table_id people, :name "PERSON", :base_type :type/Text}
                 :model/Field    {retired :id}     {:table_id people, :name "RETIRED", :base_type :type/Text
                                                    :active   false}]
    (f {:database db-id
        :orders   orders, :same same, :retyped retyped, :user-set user-set, :production production
        :copy-only copy-only, :json json, :nested nested
        :new-table new-table, :new-field new-field
        :people   people, :person person, :retired retired})))

(defn- replace-copy!
  "Record that the worktree this thread works in has a copy of the Table with `table-id` with the columns
  `field-copies`."
  [table-id field-copies]
  (table-workspace-copy/replace-table-copies! [{:table_id table-id, :fields field-copies}]))

(defn- record-copies!
  "Record the copies of the edge cases `ids` in the worktree this thread works in."
  [{:keys [orders same retyped user-set copy-only json new-table new-field]}]
  (replace-copy!
   orders
   [{:field_id same, :name "same", :base_type :type/Integer, :database_type "INT", :database_position 3
     :semantic_type :type/Category, :database_is_pk false, :has_field_values :list}
    {:field_id retyped, :name "RETYPED", :base_type :type/Text, :database_type "VARCHAR", :database_position 2
     :semantic_type :type/Category, :has_field_values :list, :database_required true}
    {:field_id user-set, :name "USER_SET", :base_type :type/Text, :database_type "VARCHAR", :database_position 1
     :semantic_type :type/Category, :has_field_values :list}
    {:field_id copy-only, :name "COPY_ONLY", :base_type :type/Text, :database_type "VARCHAR", :database_position 0}
    {:field_id json, :name "JSON", :base_type :type/JSON, :database_type "JSON", :database_position 4}])
  (replace-copy!
   new-table
   [{:field_id new-field, :name "NEW_FIELD", :base_type :type/Text, :database_type "VARCHAR", :database_position 0}]))

(defn- rows
  "Every column of each row of `model` with one of `ids`, by id, as this thread reads them."
  [model ids]
  (t2/select-pk->fn #(into {} %) model :id [:in ids]))

(defn- table-ids [ids]
  (vals (select-keys ids [:orders :new-table :people])))

(defn- field-ids [ids]
  (vals (dissoc ids :database :orders :new-table :people)))

(defn- tables-and-fields [ids]
  [(rows :model/Table (table-ids ids)) (rows :model/Field (field-ids ids))])

(deftest default-worktree-reads-copy-records-test
  (with-copy-worktrees []
    (do-with-copied-tables
     (fn [{:keys [orders same retyped user-set production copy-only json nested new-table new-field people person]
           :as   ids}]
       (field-user-settings/upsert-field-user-settings! (t2/select-one :model/Field :id user-set)
                                                        {:semantic_type :type/Score, :has_field_values :search
                                                         :display_name  "Mine"})
       (let [stored (tables-and-fields ids)]
         (record-copies! ids)
         (let [[tables fields] (tables-and-fields ids)]
           (testing "a Table is active when it is stored active or has a copy"
             (is (= {orders true, new-table true, people true} (update-vals tables :active))))
           (testing "a top-level Field of a copied Table is active when the copy has it, and a nested one when it was"
             (is (= {same true, retyped true, user-set true, production false, copy-only true, json true, nested true
                     new-field true, person true, (:retired ids) false}
                    (update-vals fields :active))))
           (testing "a column of the copy has the name, the types and the flags that it has there"
             (is (=? {:name "same", :base_type :type/Integer, :database_position 3, :database_is_pk false}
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
           (testing "a Table without a copy reads as stored"
             (is (= (select-keys (first stored) [people]) (select-keys tables [people])))
             (is (= (select-keys (second stored) [person]) (select-keys fields [person]))))
           (testing "the scope of stored rows reads none of it"
             (is (= stored (mdb/with-stored-rows-scope (tables-and-fields ids))))
             (testing "and neither does the scope of every worktree"
               (is (= stored (mdb/with-all-worktrees-scope (tables-and-fields ids))))))))))))

(deftest another-worktree-reads-copy-records-of-default-worktree-test
  (when config/ee-available?
    (with-copy-worktrees []
      (worktree.tu/with-worktree [worktree-id]
        (do-with-copied-tables
         (fn [{:keys [retyped user-set person] :as ids}]
           (record-copies! ids)
           (testing "a worktree that set nothing reads what the default worktree reads"
             (is (= (tables-and-fields ids)
                    (mdb/with-worktree-scope worktree-id (tables-and-fields ids)))))
           (mdb/with-worktree-scope worktree-id
             (doseq [id [user-set person]]
               (field-user-settings/upsert-field-user-settings! (t2/select-one :model/Field :id id)
                                                                {:semantic_type :type/Score, :display_name "Ours"}))
             (let [fields (rows :model/Field (field-ids ids))]
               (testing "its own settings win over the copy"
                 (is (=? {:semantic_type :type/Score, :display_name "Ours", :base_type :type/Text} (fields user-set)))
                 (is (=? {:semantic_type :type/Score, :display_name "Ours", :base_type :type/Text} (fields person))))
               (testing "and leave the other Fields of the copy alone"
                 (is (=? {:semantic_type :type/Category, :base_type :type/Text} (fields retyped))))))
           (testing "its settings stay in that worktree"
             (is (=? {:semantic_type :type/Category, :base_type :type/Text}
                     (t2/select-one :model/Field :id user-set))))))))))

(deftest cheaper-views-return-the-same-rows-test
  (testing "with no copy record of the default worktree, each reader gets the same rows with and without the views that
            lay the records over the Tables and Fields"
    (when config/ee-available?
      (with-copy-worktrees []
        (worktree.tu/with-worktree [worktree-id]
          (do-with-copied-tables
           (fn [{:keys [user-set person] :as ids}]
             (doseq [[scope-id type] {mdb/default-worktree-id :type/Score, worktree-id :type/Share}]
               (mdb/with-worktree-scope scope-id
                 (field-user-settings/upsert-field-user-settings! (t2/select-one :model/Field :id user-set)
                                                                  {:semantic_type type, :has_field_values :search})
                 (field-user-settings/upsert-field-user-settings! (t2/select-one :model/Field :id person)
                                                                  {:coercion_strategy :Coercion/ISO8601->DateTime
                                                                   :effective_type    :type/DateTime})))
             (let [read-all #(tables-and-fields ids)]
               (doseq [scope-id [mdb/default-worktree-id worktree-id]]
                 (testing (str "worktree " scope-id)
                   (mdb/with-worktree-scope scope-id
                     (let [cheap (with-copy-worktrees [] (read-all))]
                       (is (= cheap (with-copy-worktrees [mdb/default-worktree-id] (read-all))))
                       (testing "also while another worktree has a record"
                         (mdb/with-worktree-scope worktree-id
                           (record-copies! ids))
                         (is (= cheap (with-copy-worktrees [mdb/default-worktree-id] (read-all)))))))))))))))))

(deftest copy-worktrees-cache-test
  (let [expired 61
        ;; temporary rows live in a transaction, in which a process asks nothing
        outside-transaction (fn [thunk]
                              (mt/with-dynamic-fn-redefs [mdb.connection/in-transaction? (constantly false)]
                                (thunk)))]
    (do-with-copied-tables
     (fn [ids]
       (with-copy-worktrees []
         (record-copies! ids))
       (testing "a process that knows of no record finds a record of another node once its answer is too old"
         (is (false? (copy.tu/do-with-copy-worktrees [] 0 #(outside-transaction mdb/default-worktree-copies?))))
         (is (true? (copy.tu/do-with-copy-worktrees [] expired #(outside-transaction mdb/default-worktree-copies?)))))
       (testing "but asks nothing inside a transaction"
         (is (false? (copy.tu/do-with-copy-worktrees [] expired mdb/default-worktree-copies?))))
       (testing "a delete of the last record leads back to the stored rows once the answer is too old"
         (table-workspace-copy/delete-all-copies!)
         (is (true? (copy.tu/do-with-copy-worktrees [mdb/default-worktree-id] 0
                                                    #(outside-transaction mdb/default-worktree-copies?))))
         (is (false? (copy.tu/do-with-copy-worktrees [mdb/default-worktree-id] expired
                                                     #(outside-transaction mdb/default-worktree-copies?)))))))))

(deftest copy-record-in-a-transaction-test
  (with-copy-worktrees []
    (do-with-copied-tables
     (fn [{:keys [new-table] :as ids}]
       (let [active? #(t2/select-one-fn :active :model/Table :id new-table)]
         (testing "the next statement of the transaction that writes a record reads it"
           (t2/with-transaction [_conn nil {:rollback-only true}]
             (record-copies! ids)
             (is (true? (active?)))))
         (testing "after a rollback the process forgets the write, and the Table reads as stored"
           (is (false? (mdb/default-worktree-copies?)))
           (is (false? (active?)))))))))

(deftest a-read-between-the-insert-and-its-commit-keeps-the-record-in-view-test
  (with-copy-worktrees []
    (do-with-copied-tables
     (fn [ids]
       (record-copies! ids)
       (testing "another thread that reads before the commit finds no record, and drops nothing that was just written"
         (#'mdb.worktree/refresh-copy-worktrees! (constantly #{}))
         (is (true? (mdb/default-worktree-copies?))))))))

(deftest updates-write-the-stored-row-test
  (testing "a change to the value that the copy shows is written to the stored row, which has another value"
    (with-copy-worktrees []
      (do-with-copied-tables
       (fn [{:keys [retyped] :as ids}]
         (record-copies! ids)
         (is (= :type/Category (t2/select-one-fn :semantic_type :model/Field :id retyped)))
         (field/update-fields! [{:id retyped, :semantic_type :type/Category}])
         (is (= :type/Category (mdb/with-stored-rows-scope
                                 (t2/select-one-fn :semantic_type :model/Field :id retyped)))))))))

(defn- records
  "The Table and Field ids of the copy records of `worktree-id`."
  [worktree-id]
  (mdb/with-worktree-scope worktree-id
    {:tables (t2/select-fn-set :table_id :model/TableWorkspaceCopy)
     :fields (t2/select-fn-set :field_id :model/FieldWorkspaceCopy)}))

(deftest writes-in-every-worktree-at-once-are-refused-test
  (do-with-copied-tables
   (fn [{:keys [orders same] :as ids}]
     (with-copy-worktrees []
       (record-copies! ids)
       (let [before (records mdb/default-worktree-id)]
         (doseq [[write thunk] {"replace"  #(replace-copy! orders [])
                                "renew"    #(table-workspace-copy/renew-table-copies! [orders])
                                "analysis" #(table-workspace-copy/update-analysis! [{:id same :preview_display false}]
                                                                                   nil)
                                "delete"   #(table-workspace-copy/delete-copies-of-databases! [(:database ids)])
                                "delete all" table-workspace-copy/delete-all-copies!}]
           (testing write
             (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can only be changed in one worktree"
                                   (mdb/with-all-worktrees-scope (thunk))))
             (is (= before (records mdb/default-worktree-id))))))))))

(defn- refusal
  "The `ex-data` of what `thunk` throws, with its message as `:message`, or `:no-throw`."
  [thunk]
  (try (thunk) :no-throw
       (catch Throwable e (assoc (ex-data e) :message (ex-message e)))))

(deftest a-copy-has-only-fields-of-its-table-test
  (do-with-copied-tables
   (fn [{:keys [database orders same person] :as ids}]
     (mt/with-temp [:model/Table {empty-table :id} {:db_id database, :name "EMPTY"}]
       (with-copy-worktrees []
         (record-copies! ids)
         (let [before (records mdb/default-worktree-id)
               column (fn [field-id] {:field_id field-id, :name "X", :base_type :type/Text, :database_type "TEXT"
                                      :database_position 0})]
           (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can only have Fields of that Table"
                                 (replace-copy! orders [(column same) (column person)])))
           (testing "also for a Table with no Fields"
             (is (=? {:status-code 400, :table-id empty-table, :field-ids #(= [same] (vec %))
                      :message     "The copy of a Table can only have Fields of that Table."}
                     (refusal #(replace-copy! empty-table [(column same)])))))
           (testing "and writes nothing"
             (is (= before (records mdb/default-worktree-id))))))))))

(deftest a-copy-of-an-archived-table-is-refused-test
  (do-with-copied-tables
   (fn [{:keys [orders same] :as ids}]
     (with-copy-worktrees []
       (record-copies! ids)
       (t2/update! :model/Table :id orders {:archived_at (t/offset-date-time)})
       (let [before  (records mdb/default-worktree-id)
             refused {:status-code 400, :table-ids [orders]
                      :message     "A copy of an archived Table cannot be recorded."}]
         (testing "replace"
           (is (=? refused (refusal #(replace-copy! orders [{:field_id same, :name "X", :base_type :type/Text
                                                             :database_type "TEXT", :database_position 0}])))))
         (testing "renew"
           (is (=? refused (refusal #(table-workspace-copy/renew-table-copies! [orders])))))
         (testing "and nothing is written"
           (is (= before (records mdb/default-worktree-id)))))))))

(deftest a-copy-has-only-top-level-fields-test
  (do-with-copied-tables
   (fn [{:keys [orders json nested]}]
     (with-copy-worktrees []
       (let [column (fn [field-id] {:field_id field-id, :name "X", :base_type :type/Text, :database_type "TEXT"
                                    :database_position 0})]
         (testing "a copy of a top-level Field is written"
           (replace-copy! orders [(column json)])
           (is (= {:tables #{orders}, :fields #{json}} (records mdb/default-worktree-id))))
         (testing "a copy of a nested Field is refused"
           (is (=? {:status-code 400, :table-id orders, :field-ids #(= [nested] (vec %))}
                   (refusal #(replace-copy! orders [(column json) (column nested)]))))
           (testing "and writes nothing"
             (is (= {:tables #{orders}, :fields #{json}} (records mdb/default-worktree-id))))))))))

(defn- do-with-committed-tables!
  "Call `f` with the ids of a committed Database and of two of its Tables, each with one Field, outside the transaction
  of `mt/with-temp`, so that other threads read them."
  [f]
  (mt/with-model-cleanup [:model/Database]
    (let [db-id (t2/insert-returning-pk! :model/Database (mt/with-temp-defaults :model/Database))]
      (f db-id (vec (for [table-name ["T1" "T2"]]
                      (let [table-id (t2/insert-returning-pk! :model/Table
                                                              {:db_id db-id, :name table-name, :active false})]
                        [table-id (t2/insert-returning-pk! :model/Field
                                                           {:table_id table-id, :name "F", :base_type :type/Text
                                                            :database_type "TEXT", :active false})])))))))

(deftest deletes-and-a-copy-write-wait-for-each-other-test
  (with-copy-worktrees []
    (doseq [[what delete! held-after]
            [["a delete of the copies of the Database, held after it read the records"
              #(table-workspace-copy/delete-copies-of-databases! [%])
              #'warehouse-schema.db/table-workspace-copies-of-databases]
             ["a delete of the copies of the Database, held between the deletes of Table and Field records"
              #(table-workspace-copy/delete-copies-of-databases! [%])
              #'warehouse-schema.db/delete-table-workspace-copies-of-databases!]
             ["a delete of every copy, held after it read the records"
              (fn [_db-id] (table-workspace-copy/delete-all-copies!))
              #'warehouse-schema.db/all-table-workspace-copies]]]
      (testing (str "a copy write of another Table that starts during " what)
        (do-with-committed-tables!
         (fn [db-id [[t1 f1] [t2 f2]]]
           (let [column  (fn [field-id] [{:field_id field-id, :name "F", :base_type :type/Text, :database_type "TEXT"
                                          :database_position 0}])
                 held    (promise)
                 release (promise)
                 ;; `a-var` as it is, or, when it is `held-after`, held after it returns until the release
                 hold-at (fn [a-var]
                           (let [orig (mt/original-fn a-var)]
                             (fn [& args]
                               (let [result (apply orig args)]
                                 (when (= a-var held-after)
                                   (deliver held true)
                                   (deref release 30000 :timeout))
                                 result))))
                 deleted (atom [])
                 record  (fn [topic event]
                           (when (= :event/table-workspace-copy-delete topic)
                             (swap! deleted into (map (comp :table_id :previous-object)) (:changes event)))
                           event)]
             (replace-copy! t1 (column f1))
             (with-redefs-fn {#'events.impl/publish-event! record, #'events/publish-event! record}
               (fn []
                 (mt/with-dynamic-fn-redefs [warehouse-schema.db/table-workspace-copies-of-databases
                                             (hold-at #'warehouse-schema.db/table-workspace-copies-of-databases)
                                             warehouse-schema.db/delete-table-workspace-copies-of-databases!
                                             (hold-at #'warehouse-schema.db/delete-table-workspace-copies-of-databases!)
                                             warehouse-schema.db/all-table-workspace-copies
                                             (hold-at #'warehouse-schema.db/all-table-workspace-copies)]
                   (let [deleter (future (delete! db-id))
                         _       (is (true? (deref held 30000 :timeout)))
                         writer  (future (replace-copy! t2 (column f2)))]
                     ;; time for a write that does not wait to commit while the delete is held; one that waits is
                     ;; unaffected
                     (deref writer 1000 nil)
                     (deliver release true)
                     @deleter
                     @writer))))
             (testing "the event names the Table whose records were there before"
               (is (= [t1] @deleted)))
             (testing "the copy of the other Table is kept whole"
               (is (= {:tables #{t2}, :fields #{f2}} (records mdb/default-worktree-id)))))))))))

(deftest delete-events-carry-the-deleted-records-test
  (do-with-copied-tables
   (fn [{:keys [database orders new-table] :as ids}]
     (with-copy-worktrees []
       (doseq [[delete delete!] {"of the copies of Databases" #(table-workspace-copy/delete-copies-of-databases!
                                                                [database])
                                 "of every copy"              table-workspace-copy/delete-all-copies!}]
         (testing delete
           (record-copies! ids)
           (let [seen   (atom [])
                 record (fn [topic event]
                          (when (= :event/table-workspace-copy-delete topic)
                            (swap! seen conj
                                   {:models   (set (map (comp t2/model :previous-object) (:changes event)))
                                    :deleted  (set (map (comp :table_id :previous-object) (:changes event)))
                                    :readable (t2/select-fn-set :table_id :model/TableWorkspaceCopy)}))
                          event)]
             (with-redefs-fn {#'events.impl/publish-event! record, #'events/publish-event! record}
               delete!)
             (testing "one event carries the Table records it deletes, which a consumer can still read"
               (is (= [{:models   #{:model/TableWorkspaceCopy}
                        :deleted  #{orders new-table}
                        :readable #{orders new-table}}]
                      @seen))))))))))

(deftest deletes-keep-the-records-of-other-databases-and-worktrees-test
  (when config/ee-available?
    (do-with-copied-tables
     (fn [{:keys [orders new-table same new-field] :as ids}]
       (mt/with-temp [:model/Database {other-db :id}    {}
                      :model/Table    {other-table :id} {:db_id other-db}
                      :model/Field    {other-field :id} {:table_id other-table, :name "OTHER", :base_type :type/Text}]
         (worktree.tu/with-worktree [worktree-id]
           (with-copy-worktrees []
             (let [column (fn [field-id] [{:field_id field-id, :name "X", :base_type :type/Text, :database_type "TEXT"
                                           :database_position 0}])]
               (record-copies! ids)
               (replace-copy! other-table (column other-field))
               (mdb/with-worktree-scope worktree-id
                 (replace-copy! orders (column same)))
               (testing "premise: both worktrees have records"
                 (is (= #{orders new-table other-table} (:tables (records mdb/default-worktree-id))))
                 (is (= {:tables #{orders}, :fields #{same}} (records worktree-id))))
               (table-workspace-copy/delete-copies-of-databases! [(:database ids)])
               (testing "the records of another Database stay"
                 (is (= {:tables #{other-table}, :fields #{other-field}} (records mdb/default-worktree-id))))
               (testing "the records of another worktree stay"
                 (is (= {:tables #{orders}, :fields #{same}} (records worktree-id))))
               (is (not (contains? (:fields (records mdb/default-worktree-id)) new-field)))))))))))

(deftest analysis-writes-only-analysis-columns-test
  (do-with-copied-tables
   (fn [{:keys [orders same] :as ids}]
     (with-copy-worktrees []
       (record-copies! ids)
       (let [copy     #(into {} (t2/select-one :model/FieldWorkspaceCopy :field_id same))
             copy-id  (get (table-workspace-copy/read-copy-ids [orders]) orders)
             before   (copy)]
         (testing "a column that analysis does not find is refused"
           (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid input"
                                 (table-workspace-copy/update-analysis! [{:id same :name "renamed"}] copy-id)))
           (is (= before (copy))))
         (testing "the analysis of a copy that a later run wrote again changes nothing"
           (table-workspace-copy/renew-table-copies! [orders])
           (table-workspace-copy/update-analysis! [{:id same :preview_display false}] copy-id)
           (is (true? (:preview_display (copy)))))
         (testing "the analysis of the current copy changes the record"
           (table-workspace-copy/update-analysis! [{:id same :preview_display false}] nil)
           (is (false? (:preview_display (copy))))))))))

(defn- counted!
  "The lower of two statement counts of `write!` called with `n`. Call it once first and discard the result."
  [write! n]
  (min (events.tu/statement-count! #(write! n)) (events.tu/statement-count! #(write! n))))

(deftest writes-take-statements-that-do-not-grow-with-the-fields-test
  (mt/with-temp [:model/Database {db-id :id}    {}
                 :model/Table    {table-id :id} {:db_id db-id}]
    (let [field-ids (vec (for [i (range 6)]
                           (t2/insert-returning-pk! :model/Field {:table_id table-id, :name (str "F" i)
                                                                  :base_type :type/Text, :database_type "TEXT"})))
          columns   (fn [n] (vec (for [[i field-id] (map-indexed vector (take n field-ids))]
                                   {:field_id field-id, :name (str "F" i), :base_type :type/Text
                                    :database_type "TEXT", :database_position i})))]
      (with-copy-worktrees []
        (testing "replace"
          (let [replace! #(replace-copy! table-id (columns %))]
            (counted! replace! 1)
            (is (= (counted! replace! 2) (counted! replace! 6)))))
        (testing "analysis"
          (let [analyze! (fn [n] (table-workspace-copy/update-analysis!
                                  (mapv #(hash-map :id % :preview_display false) (take n field-ids)) nil))]
            (counted! analyze! 1)
            (is (= (counted! analyze! 2) (counted! analyze! 6)))))))))

(deftest writes-take-statements-that-do-not-grow-with-the-tables-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (let [tables (vec (for [i (range 6)]
                        (let [table-id (t2/insert-returning-pk! :model/Table {:db_id db-id, :name (str "T" i)
                                                                              :active true})]
                          {:table_id table-id
                           :fields   [{:field_id          (t2/insert-returning-pk! :model/Field
                                                                                   {:table_id table-id, :name "F"
                                                                                    :base_type :type/Text
                                                                                    :database_type "TEXT"})
                                       :name              "F"
                                       :base_type         :type/Text
                                       :database_type     "TEXT"
                                       :database_position 0}]})))]
      (with-copy-worktrees []
        (testing "replace"
          (let [replace! #(table-workspace-copy/replace-table-copies! (subvec tables 0 %))]
            (counted! replace! 1)
            (is (= (counted! replace! 2) (counted! replace! 6)))))
        (testing "renew"
          (let [renew! #(table-workspace-copy/renew-table-copies! (mapv :table_id (subvec tables 0 %)))]
            (counted! renew! 1)
            (is (= (counted! renew! 2) (counted! renew! 6)))))))))

(deftest delete-of-database-copies-takes-statements-that-do-not-grow-with-the-databases-test
  (with-copy-worktrees []
    (mt/with-model-cleanup [:model/Database]
      (let [database! (fn []
                        (let [db-id    (t2/insert-returning-pk! :model/Database (mt/with-temp-defaults :model/Database))
                              table-id (t2/insert-returning-pk! :model/Table {:db_id db-id, :name "T", :active true})
                              field-id (t2/insert-returning-pk! :model/Field {:table_id table-id, :name "F"
                                                                              :base_type :type/Text
                                                                              :database_type "TEXT"})]
                          {:db-id db-id, :copy {:table_id table-id, :fields [{:field_id field-id, :name "F"
                                                                              :base_type :type/Text
                                                                              :database_type "TEXT"
                                                                              :database_position 0}]}}))
            made      (vec (repeatedly 6 database!))
            delete!   (fn [n]
                        (let [some-made (subvec made 0 n)]
                          (table-workspace-copy/replace-table-copies! (mapv :copy some-made))
                          (events.tu/statement-count!
                           #(table-workspace-copy/delete-copies-of-databases! (mapv :db-id some-made)))))
            count-for (fn [n] (min (delete! n) (delete! n)))]
        (count-for 1)
        (testing "premise: the delete deletes the records"
          (is (= {:tables nil, :fields nil} (records mdb/default-worktree-id))))
        (is (= (count-for 2) (count-for 6)))))))
