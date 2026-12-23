(ns metabase.warehouse-schema.models.table-user-settings-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.warehouse-schema.db :as warehouse-schema.db]
   [metabase.warehouse-schema.models.table-user-settings :as table-user-settings]
   [toucan2.core :as t2]))

(defn- user-table
  "The Table row."
  [table-id]
  (t2/select-one :model/Table :id table-id))

(deftest table-user-settings-write-table-row-test
  (mt/with-temp [:model/Table {table-id :id :as table} {:name         "sync_name"
                                                        :display_name "Sync Name"
                                                        :description  "sync description"
                                                        :entity_type  :entity/GenericTable}]
    (table-user-settings/upsert-table-user-settings! table {:display_name "User Name" :description nil})
    (testing "user values, user NULL included, are written to Table; rest of row is intact"
      (is (=? {:id table-id :display_name "User Name" :description nil :entity_type :entity/GenericTable}
              (user-table table-id))))
    (testing "settings record which columns user set"
      (is (=? {:display_name "User Name" :description nil :description_set true}
              (t2/select-one :model/TableUserSettings :table_id table-id))))
    (testing "unsetting leaves Table as it is for sync to take over"
      (table-user-settings/unset-table-user-settings! table [:display_name :description])
      (is (=? {:display_name "User Name" :description nil} (user-table table-id)))
      (is (nil? (t2/select-one :model/TableUserSettings :table_id table-id))))))

(deftest not-null-columns-need-no-flag-test
  (testing "a NULL in a column that is NOT NULL on the Table can only mean the user set nothing"
    (mt/with-temp [:model/Table {table-id :id :as table} {:field_order :database}]
      (is (= :database (:field_order (user-table table-id))))
      (table-user-settings/upsert-table-user-settings! table {:field_order :alphabetical})
      (is (= :alphabetical (:field_order (user-table table-id))))
      (testing "clearing it keeps the Table's value, and drops the row it emptied"
        (table-user-settings/unset-table-user-settings! table [:field_order])
        (is (= :alphabetical (:field_order (user-table table-id))))
        (is (nil? (t2/select-one :model/TableUserSettings :table_id table-id)))))))

(deftest data-layer-is-recorded-test
  (testing "setting data_layer records it as the user's choice"
    (mt/with-temp [:model/Table {table-id :id :as table} {}]
      (table-user-settings/upsert-table-user-settings! table {:data_layer :hidden})
      (is (=? {:data_layer :hidden} (user-table table-id)))
      (is (true? (t2/select-one-fn :data_layer_set :model/TableUserSettings :table_id table-id)))
      (table-user-settings/upsert-table-user-settings! table {:data_layer :internal})
      (is (=? {:data_layer :internal} (user-table table-id))))))

(deftest publishing-is-recorded-as-a-pair-test
  (testing "collection_id is only meaningful alongside is_published, which is NOT NULL and answers for the pair"
    (mt/with-temp [:model/Collection {collection-id :id} {}
                   :model/Table      {table-id :id :as table} {}]
      (table-user-settings/upsert-table-user-settings! table {:is_published true :collection_id collection-id})
      (is (=? {:is_published true :collection_id collection-id}
              (t2/select-one :model/TableUserSettings :table_id table-id)))
      (testing "a Table published into the root collection keeps its NULL collection_id"
        (table-user-settings/upsert-table-user-settings! table {:is_published true :collection_id nil})
        (is (=? {:is_published true :collection_id nil}
                (t2/select-one :model/TableUserSettings :table_id table-id)))))))

(deftest only-published-tables-sit-in-collections-test
  (mt/with-temp [:model/Collection {coll-id :id} {}
                 :model/Table      {table-id :id} {}]
    (testing "inserting settings that put unpublished Table into Collection is refused"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Only a published Table can be in a Collection"
                            (t2/insert! :model/TableUserSettings {:table_id table-id :collection_id coll-id})))
      (is (nil? (t2/select-one :model/TableUserSettings :table_id table-id))))
    (t2/insert! :model/TableUserSettings {:table_id table-id :display_name "Unpublished"})
    (testing "putting an unpublished Table into a Collection is refused"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Only a published Table can be in a Collection"
                            (t2/update! :model/TableUserSettings :table_id table-id {:collection_id coll-id}))))
    (testing "publishing a Table into a Collection is accepted"
      (t2/update! :model/TableUserSettings :table_id table-id {:is_published true :collection_id coll-id})
      (is (= [true coll-id] ((juxt :is_published :collection_id)
                             (t2/select-one :model/TableUserSettings :table_id table-id)))))
    (testing "unpublishing a Table while it stays in its Collection is refused"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Only a published Table can be in a Collection"
                            (t2/update! :model/TableUserSettings :table_id table-id {:is_published false}))))
    (testing "a published Table without a Collection is accepted"
      (t2/update! :model/TableUserSettings :table_id table-id {:collection_id nil})
      (is (= [true nil] ((juxt :is_published :collection_id)
                         (t2/select-one :model/TableUserSettings :table_id table-id)))))))

(deftest collection-of-published-table-test
  (testing "collection_id FK constraint prevents referencing non-existent collection"
    (mt/with-temp [:model/Table {table-id :id} {}]
      (is (thrown?
           Exception
           (t2/with-transaction [_conn]
             (t2/insert! :model/TableUserSettings
                         {:table_id table-id :is_published true :collection_id Integer/MAX_VALUE}))))
      (is (= table-id (:id (user-table table-id))))))
  (testing "deleting a collection unpublishes the tables in it"
    (mt/with-temp [:model/Collection {coll-id :id} {:name "Test Collection"}
                   :model/Table {table-1-id :id} {}
                   :model/TableUserSettings _ {:table_id table-1-id :is_published true :collection_id coll-id}
                   :model/Table {table-2-id :id} {}
                   :model/TableUserSettings _ {:table_id table-2-id :is_published true :collection_id coll-id}]
      (collection/delete-collections! [coll-id])
      (is (= #{[false nil]} (t2/select-fn-set (juxt :is_published :collection_id) :model/TableUserSettings
                                              :table_id [:in [table-1-id table-2-id]]))))))

(deftest bulk-upsert-test
  (testing "a bulk edit records the same values on every Table it names"
    (mt/with-temp [:model/Table {t1 :id} {}
                   :model/Table {t2 :id} {}]
      (table-user-settings/upsert-table-user-settings-for-tables! #{t1 t2} {:owner_email "owner@example.com"})
      (is (= ["owner@example.com" "owner@example.com"]
             (map (comp :owner_email user-table) [t1 t2])))
      (is (= 2 (count (warehouse-schema.db/table-ids-with-user-settings #{t1 t2})))))))

(deftest invariants-hold-however-the-row-is-written-test
  (testing "the model's hooks, not just the upsert fns, enforce what has to hold of a settings row -- so a serdes
            import or any other writer cannot store one that readers would misread"
    (mt/with-temp [:model/Database {db-id :id}    {}
                   :model/Table    {table-id :id :as table} {:db_id db-id}
                   :model/Field    {field-id :id} {:table_id table-id}]
      (testing "a written column carries its _set flag, on insert and on update"
        (t2/insert! :model/FieldUserSettings {:field_id field-id :description "d"})
        (is (true? (t2/select-one-fn :description_set :model/FieldUserSettings :field_id field-id)))
        (t2/update! :model/FieldUserSettings :field_id field-id {:semantic_type :type/Category})
        (is (true? (t2/select-one-fn :semantic_type_set :model/FieldUserSettings :field_id field-id))))
      (testing "a flag the writer set itself is left alone, which is how a value is taken back"
        (t2/insert! :model/TableUserSettings {:table_id table-id :display_name "n" :description "d"})
        (t2/update! :model/TableUserSettings :table_id table-id {:description nil :description_set false})
        (is (false? (t2/select-one-fn :description_set :model/TableUserSettings :table_id table-id))))
      (testing "a change the Table refuses rolls back its settings too"
        (table-user-settings/upsert-table-user-settings! table {:data_authority :computed})
        (is (thrown-with-msg? Exception #"Cannot set data_authority back to unconfigured"
                              (table-user-settings/upsert-table-user-settings! table {:data_authority :unconfigured})))
        (is (= :computed (t2/select-one-fn :data_authority :model/TableUserSettings :table_id table-id)))
        (is (= :computed (:data_authority (user-table table-id))))))))

(deftest bulk-upsert-rolls-back-settings-test
  (testing "a bulk change one Table refuses leaves the settings of every Table as they were"
    (mt/with-temp [:model/Table {t1 :id} {:data_source :metabase-transform}
                   :model/Table {t2 :id} {}]
      (is (thrown-with-msg? Exception #"Cannot change data_source from metabase-transform"
                            (table-user-settings/upsert-table-user-settings-for-tables! #{t1 t2} {:data_source :ingested})))
      (is (empty? (warehouse-schema.db/table-ids-with-user-settings #{t1 t2})))
      (is (= [:metabase-transform nil] (map (comp :data_source user-table) [t1 t2]))))))

(deftest custom-order-fields-test
  (testing "a custom order is recorded as the Fields' user custom_position and applied to their position"
    (mt/with-temp [:model/Table {table-id :id :as table} {}
                   :model/Field {f1 :id}                {:table_id table-id :name "A"}
                   :model/Field {f2 :id}                {:table_id table-id :name "B"}]
      (table-user-settings/custom-order-fields! table [f2 f1])
      (is (= :custom (:field_order (user-table table-id))))
      (is (= {f2 0 f1 1} (t2/select-fn->fn :field_id :custom_position :model/FieldUserSettings :field_id [:in [f1 f2]])))
      (is (= [f2 f1] (t2/select-pks-vec :model/Field :table_id table-id {:order-by [[:position :asc]]})))
      (is (= {f2 0 f1 1} (t2/select-pk->fn :custom_position :model/Field :table_id table-id))))))

(deftest deleting-settings-keeps-table-row-test
  (testing "deleting the settings leaves the Table as it is for sync to take over"
    (mt/with-temp [:model/Table {table-id :id :as table} {:name "sync_name" :data_authority :unconfigured}]
      (table-user-settings/upsert-table-user-settings! table {:data_authority :computed
                                                              :display_name   "User Name"
                                                              :description    "user description"})
      (table-user-settings/delete-table-user-settings! (table-user-settings/ids-of-tables [table-id]))
      (is (=? {:data_authority :computed :description "user description" :display_name "User Name"}
              (user-table table-id)))
      (is (nil? (t2/select-one :model/TableUserSettings :table_id table-id))))))

(deftest upsert-after-concurrent-insert-updates-stored-row-test
  (testing "settings another writer inserts between the read and the insert are updated, not duplicated"
    (mt/with-temp [:model/Table {table-id :id :as table} {}]
      (t2/insert! :model/TableUserSettings {:table_id table-id :display_name "Other Writer"})
      (let [reads    (atom 0)
            original (mt/original-fn #'warehouse-schema.db/table-user-settings)]
        (mt/with-dynamic-fn-redefs [warehouse-schema.db/table-user-settings (fn [id]
                                                                              (when (> (swap! reads inc) 1)
                                                                                (original id)))]
          (table-user-settings/upsert-table-user-settings! table {:description "User Description"})))
      (is (=? [{:display_name "Other Writer" :description "User Description" :description_set true}]
              (t2/select :model/TableUserSettings :table_id table-id)))
      (is (= "User Description" (:description (user-table table-id)))))))

(deftest retired-authoritative-data-authority-serdes-import-test
  (testing "Importing the retired authoritative data_authority in settings keeps the Table's own value (BOT-2735)"
    (mt/with-temp [:model/Table {table-id :id :as table} {:is_upload true :data_authority :ingested}]
      (table-user-settings/upsert-table-user-settings! table {:data_authority :ingested})
      (let [settings  (t2/select-one :model/TableUserSettings :table_id table-id)
            extracted (first (serialization/export-batch :model/TableUserSettings [settings]))]
        (serialization/load :model/TableUserSettings [(assoc extracted :data_authority "authoritative")])
        (is (= {:settings nil, :table :ingested}
               {:settings (t2/select-one-fn :data_authority :model/TableUserSettings :table_id table-id)
                :table    (t2/select-one-fn :data_authority :model/Table :id table-id)}))))))

(deftest required-filter-and-default-segment-test
  (let [rule {:type "filter" :operator "time-interval" :args [-30 "day"]}]
    (mt/with-temp [:model/Table   {table-id :id :as table} {}
                   :model/Field   {field-id :id}           {:table_id table-id :base_type :type/DateTime}
                   :model/Segment {segment-id :id}         {:table_id table-id}]
      (table-user-settings/upsert-table-user-settings!
       table {:required_filter_field_id field-id
              :required_filter_default  rule
              :required_filter_set_at   (t/offset-date-time)
              :default_segment_id       segment-id})
      (testing "the Table row holds the required filter"
        (is (=? {:required_filter_field_id field-id :required_filter_default rule :required_filter_set_at some?}
                (user-table table-id))))
      (testing "the settings hold the required filter and the default segment, which the Table row does not"
        (is (=? {:required_filter_field_id field-id :required_filter_default rule :required_filter_set_at some?
                 :default_segment_id segment-id}
                (t2/select-one :model/TableUserSettings :table_id table-id)))
        (is (not (contains? (user-table table-id) :default_segment_id)))))))

(deftest required-filter-in-worktree-test
  (when config/ee-available?
    (let [rule {:type "filter" :operator "time-interval" :args [-7 "day"]}]
      (worktree.tu/with-worktree [worktree-id]
        (mt/with-temp [:model/Table {table-id :id} {}
                       :model/Field {field-id :id} {:table_id table-id :base_type :type/DateTime}]
          (mdb/with-worktree-scope worktree-id
            (table-user-settings/upsert-table-user-settings!
             (t2/select-one :model/Table :id table-id)
             {:required_filter_field_id field-id
              :required_filter_default  rule
              :required_filter_set_at   (t/offset-date-time)})
            (testing "a worktree reads the required filter it set through v_worktree_table"
              (is (=? {:required_filter_field_id field-id :required_filter_default rule :required_filter_set_at some?}
                      (user-table table-id)))))
          (testing "the main app's Table is as it was"
            (is (=? {:required_filter_field_id nil :required_filter_default nil :required_filter_set_at nil}
                    (user-table table-id)))))))))

(deftest required-filter-in-worktree-after-field-deleted-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-temp [:model/Table {table-id :id} {}
                     :model/Field {main-field :id} {:table_id table-id :base_type :type/DateTime}
                     :model/Field {worktree-field :id} {:table_id table-id :base_type :type/DateTime}]
        (t2/update! :model/Table :id table-id {:required_filter_field_id main-field})
        (mdb/with-worktree-scope worktree-id
          (table-user-settings/upsert-table-user-settings!
           (t2/select-one :model/Table :id table-id)
           {:required_filter_field_id worktree-field
            :required_filter_default  {:type "filter" :operator "time-interval" :args [-7 "day"]}
            :required_filter_set_at   (t/offset-date-time)})
          ;; a delete that bypasses the Field write function, as in another remote sync worktree, where
          ;; ON DELETE SET NULL clears only the required field
          (t2/delete! :model/Field :id worktree-field)
          (testing "a worktree whose own required field is deleted has no rule, not the rule of the main app"
            (is (=? {:required_filter_field_id nil
                     :required_filter_default  {:type "filter" :operator "time-interval" :args [-7 "day"]}
                     :required_filter_set_at   some?}
                    (user-table table-id))))
          (testing "the main app keeps its rule"
            (mdb/with-default-worktree-scope
              (is (= main-field (:required_filter_field_id (user-table table-id)))))))))))

(deftest required-filter-clear-import-test
  (mt/with-temp [:model/Table {table-id :id :as table} {}
                 :model/Field {field-id :id}           {:table_id table-id :base_type :type/DateTime}]
    (let [set-rule! #(table-user-settings/upsert-table-user-settings!
                      table {:required_filter_field_id field-id
                             :required_filter_default  {:type "filter" :operator "time-interval" :args [-7 "day"]}
                             :required_filter_set_at   (t/offset-date-time)})]
      (set-rule!)
      (table-user-settings/upsert-table-user-settings!
       table {:required_filter_field_id nil :required_filter_default nil :required_filter_set_at nil})
      (let [cleared (first (serialization/export-batch
                            :model/TableUserSettings
                            [(t2/select-one :model/TableUserSettings :table_id table-id)]))]
        (set-rule!)
        (testing "an import of only the settings that clear the rule clears it on the Table"
          (is (= field-id (:required_filter_field_id (user-table table-id))))
          (serialization/load :model/TableUserSettings [cleared])
          (is (=? {:required_filter_set true :required_filter_field_id nil :required_filter_set_at nil}
                  (t2/select-one :model/TableUserSettings :table_id table-id)))
          (is (=? {:required_filter_field_id nil :required_filter_default nil :required_filter_set_at nil}
                  (user-table table-id))))))))

(deftest required-filter-set-at-import-test
  (mt/with-temp [:model/Table {table-id :id :as table} {}
                 :model/Field {field-id :id}           {:table_id table-id :base_type :type/DateTime}]
    (table-user-settings/upsert-table-user-settings!
     table {:required_filter_field_id field-id
            :required_filter_default  {:type "filter" :operator "time-interval" :args [-7 "day"]}
            :required_filter_set_at   (t/offset-date-time 2020 1 1 0 0 0 0 (t/zone-offset 0))})
    (let [set-ats #(vector (t2/select-one-fn :required_filter_set_at :model/TableUserSettings :table_id table-id)
                           (:required_filter_set_at (user-table table-id)))
          entity  (first (serialization/export-batch
                          :model/TableUserSettings
                          [(t2/select-one :model/TableUserSettings :table_id table-id)]))
          stored  (set-ats)]
      (testing "an import of the settings that keeps the required filter field keeps the time it was set, on the Table too"
        (serialization/load :model/TableUserSettings [entity])
        (is (= stored (set-ats))))
      (testing "an import of the settings that sets the field sets the time to the import time, on the Table too"
        (table-user-settings/upsert-table-user-settings!
         table {:required_filter_field_id nil :required_filter_default nil :required_filter_set_at nil})
        (let [before (t/minus (t/offset-date-time) (t/seconds 1))]
          (serialization/load :model/TableUserSettings [entity])
          (is (=? [#(t/after? % before) #(t/after? % before)] (set-ats))))))))

(deftest default-segment-change-skips-publication-check-test
  (mt/with-temp [:model/Table      {table-id :id :as table} {}
                 :model/Segment    {segment-id :id}         {:table_id table-id}
                 :model/Collection {collection-id :id}      {}]
    (table-user-settings/upsert-table-user-settings! table {:caveats "c"})
    ;; A settings row that is in a Collection without being published, which only a write that skips the model can make.
    (t2/update! :metabase_table_user_settings :table_id table-id {:is_published false :collection_id collection-id})
    (testing "a change of the default segment does not check the publication the change leaves as it is"
      (table-user-settings/upsert-table-user-settings! table {:default_segment_id segment-id})
      (is (= segment-id (t2/select-one-fn :default_segment_id :model/TableUserSettings :table_id table-id))))))
