(ns metabase.warehouse-schema.models.field-test
  "Tests for specific behavior related to the Field model."
  (:require
   [clojure.test :refer :all]
   [metabase.api.common :as api]
   [metabase.collections.models.collection :as collection]
   [metabase.events.test-util :as events.tu]
   [metabase.models.interface :as mi]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.sync.updates :as sync.updates]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.warehouse-schema.db :as warehouse-schema.db]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.models.field-user-settings :as field-user-settings]
   [toucan2.core :as t2]))

(deftest unknown-types-test
  (doseq [{:keys [column unknown-type fallback-type]} [{:column        :base_type
                                                        :unknown-type  :type/Amazing
                                                        :fallback-type :type/*}
                                                       {:column        :effective_type
                                                        :unknown-type  :type/Amazing
                                                        :fallback-type :type/*}
                                                       {:column        :semantic_type
                                                        :unknown-type  :type/Amazing
                                                        :fallback-type nil}
                                                       {:column        :coercion_strategy
                                                        :unknown-type  :Coercion/Amazing
                                                        :fallback-type nil}]]
    (testing (format "Field with unknown %s in DB should fall back to %s" column fallback-type)
      (mt/with-temp [:model/Field field]
        (t2/query-one {:update (t2/table-name :model/Field)
                       :set    {column (u/qualified-name unknown-type)}
                       :where  [:= :id (u/the-id field)]})
        (is (= fallback-type
               (t2/select-one-fn column :model/Field :id (u/the-id field))))))
    (testing (format "Should throw an Exception if you attempt to save a Field with an invalid %s" column)
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           (re-pattern (format "Invalid value for Field column %s: %s is not a descendant of any of these types:"
                               column unknown-type))
           (mt/with-temp [:model/Field field {column unknown-type}]
             field))))))

(deftest nested-field-names->field-id-test
  (mt/with-temp
    [:model/Database {db-id :id}              {}
     :model/Table    {table-id :id}           {:db_id db-id}
     :model/Field    {top-level-field-id :id} {:name    "top"
                                               :table_id table-id}
     :model/Field    {nested-field-id :id}    {:name    "nested"
                                               :table_id table-id
                                               :parent_id top-level-field-id}]
    (testing "happy path"
      (is (= top-level-field-id
             (field/nested-field-names->field-id table-id ["top"])))
      (is (= nested-field-id
             (field/nested-field-names->field-id table-id ["top" "nested"]))))
    (testing "return nothing if field does not exist"
      (is (= nil
             (field/nested-field-names->field-id table-id ["top" "nested" "not-exists"]))))))

;;; ---------------------------------------- Field permission delegation tests ----------------------------------------

(deftest field-can-read?-delegates-to-parent-table-denied-test
  (testing "Field can-read? delegates to parent table"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table {table-id :id} {:db_id db-id}
                   :model/Field {field-id :id} {:table_id table-id :name "test_field" :base_type :type/Integer}
                   :model/PermissionsGroup pg {}]
      (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg}])
      (t2/delete! :model/DataPermissions :db_id db-id)
      ;; Start with blocked permissions
      (data-perms/set-database-permission! pg db-id :perms/view-data :blocked)
      (data-perms/set-database-permission! pg db-id :perms/create-queries :no)
      (mt/with-test-user :rasta
        (is (not (mi/can-read? (t2/hydrate (t2/select-one :model/Field :id field-id) :can_read)))))
      ;; Grant view-data permission - field should still not be readable
      (data-perms/set-table-permission! pg table-id :perms/view-data :unrestricted)
      (mt/with-test-user :rasta
        (is (false? (boolean (mi/can-read? (t2/hydrate (t2/select-one :model/Field :id field-id) :can_read)))))))))

(deftest field-can-read?-delegates-to-parent-table-allowed-test
  (testing "Field can-read? delegates to parent table"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table {table-id :id} {:db_id db-id}
                   :model/Field {field-id :id} {:table_id table-id :name "test_field" :base_type :type/Integer}
                   :model/PermissionsGroup pg {}]
      (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg}])
      (t2/delete! :model/DataPermissions :db_id db-id)
      ;; Start with blocked permissions
      (data-perms/set-database-permission! pg db-id :perms/view-data :blocked)
      (data-perms/set-database-permission! pg db-id :perms/create-queries :no)
      (mt/with-test-user :rasta
        (is (not (mi/can-read? (t2/hydrate (t2/select-one :model/Field :id field-id) :can_read)))))
      ;; Grant view-data permission - now field should be readable
      (data-perms/set-table-permission! pg table-id :perms/view-data :unrestricted)
      (data-perms/set-table-permission! pg table-id :perms/create-queries :query-builder)
      (mt/with-test-user :rasta
        (is (true? (mi/can-read? (t2/hydrate (t2/select-one :model/Field :id field-id) :can_read))))))))

(deftest field-can-query?-delegates-to-parent-table-test
  (testing "Field can-query? delegates to parent table"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table {table-id :id} {:db_id db-id}
                   :model/Field {field-id :id} {:table_id table-id :name "test_field" :base_type :type/Integer}
                   :model/PermissionsGroup pg {}]
      (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg}])
      (t2/delete! :model/DataPermissions :db_id db-id)
      (data-perms/set-database-permission! pg db-id :perms/view-data :blocked)
      (data-perms/set-database-permission! pg db-id :perms/create-queries :no)
      ;; Grant both view-data and create-queries permissions to the table
      (data-perms/set-table-permission! pg table-id :perms/view-data :unrestricted)
      (data-perms/set-table-permission! pg table-id :perms/create-queries :query-builder)
      (mt/with-test-user :rasta
        (is (true? (mi/can-query? (t2/hydrate (t2/select-one :model/Field :id field-id) :can_query))))))))

;;; ---------------------------------- effective_type invariant guard tests -----------------------------------
;;; GHY-3388: a Field with coercion_strategy=nil and effective_type ≠ base_type is internally
;;; inconsistent — there's no coercion to justify the divergence. The model guard normalizes
;;; effective_type to base_type on insert and update so this state cannot be written by any
;;; caller (sync, API, serdes import, manual writes).

(deftest effective-type-guard-on-insert-test
  (testing "GHY-3388: inserting a field with effective_type ≠ base_type and no coercion_strategy
           gets normalized: effective_type is forced to match base_type"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table {table-id :id} {:db_id db-id}]
      (let [field-id (first (t2/insert-returning-pks!
                             :model/Field
                             {:table_id          table-id
                              :name              "broken_on_insert"
                              :display_name      "broken_on_insert"
                              :database_type     "NUMBER"
                              :base_type         :type/Number
                              :effective_type    :type/Text
                              :coercion_strategy nil
                              :position          0
                              :database_position 0}))]
        (is (=? {:base_type      :type/Number
                 :effective_type :type/Number}
                (t2/select-one :model/Field :id field-id)))))))

(deftest effective-type-guard-on-update-test
  (testing "GHY-3388: updating a field to set effective_type ≠ base_type with no coercion_strategy
           gets normalized; effective_type is forced to match base_type"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table {table-id :id} {:db_id db-id}
                   :model/Field {field-id :id} {:table_id table-id
                                                :name "broken_on_update"
                                                :base_type :type/Number
                                                :effective_type :type/Number}]
      (field/update-fields! [{:id field-id :effective_type    :type/Text
                              :coercion_strategy nil}])
      (is (=? {:base_type      :type/Number
               :effective_type :type/Number}
              (t2/select-one :model/Field :id field-id))))))

(deftest effective-type-guard-preserves-legitimate-coercion-test
  (testing "GHY-3388: a field with a real coercion_strategy keeps its custom effective_type — the
           guard only fires when coercion_strategy is nil"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table {table-id :id} {:db_id db-id}
                   :model/Field {field-id :id} {:table_id table-id
                                                :name "with_coercion"
                                                :base_type :type/Text
                                                :effective_type :type/Text}]
      (field/update-fields! [{:id field-id :effective_type    :type/Number
                              :coercion_strategy :Coercion/String->Float}])
      (is (=? {:base_type         :type/Text
               :effective_type    :type/Number
               :coercion_strategy :Coercion/String->Float}
              (t2/select-one :model/Field :id field-id))))))

(deftest effective-type-guard-clearing-coercion-resets-effective-type-test
  (testing "GHY-3388: clearing coercion_strategy without explicitly setting effective_type to
           match base_type still results in a consistent row — the guard normalizes effective_type"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table {table-id :id} {:db_id db-id}
                   :model/Field {field-id :id} {:table_id          table-id
                                                :name              "clearing_coercion"
                                                :base_type         :type/Text
                                                :effective_type    :type/Number
                                                :coercion_strategy :Coercion/String->Float}]
      ;; user clears the coercion but doesn't reset effective_type — guard catches this
      (field/update-fields! [{:id field-id :coercion_strategy nil}])
      (is (=? {:base_type         :type/Text
               :effective_type    :type/Text
               :coercion_strategy nil}
              (t2/select-one :model/Field :id field-id))))))

(defn- assert-coercion-effective-type-invariant!
  "Reads the field row and asserts the GHY-3388 invariant:
   coercion_strategy is nil ⇒ effective_type = base_type."
  [field-id label]
  (let [{:keys [base_type effective_type coercion_strategy]} (t2/select-one :model/Field :id field-id)]
    (when (nil? coercion_strategy)
      (is (= base_type effective_type)
          (format "GHY-3388 invariant violated after %s: base_type=%s effective_type=%s coercion_strategy=nil"
                  label (pr-str base_type) (pr-str effective_type))))))

(deftest effective-type-invariant-battery-test
  (testing "GHY-3388 INVARIANT: for any field row, if coercion_strategy is nil then effective_type
           must equal base_type. This battery exercises every write path that could violate the
           invariant and asserts it holds afterward. Adding a new path that writes :effective_type
           or :coercion_strategy on :model/Field should add a case here."
    (doseq [[label op]
            [["t2/insert! with broken state (effective_type ≠ base_type, coercion_strategy nil)"
              (fn [table-id]
                (first (t2/insert-returning-pks!
                        :model/Field
                        {:table_id          table-id
                         :name              "ins_broken"
                         :display_name      "ins_broken"
                         :database_type     "NUMBER"
                         :base_type         :type/Number
                         :effective_type    :type/Text
                         :coercion_strategy nil
                         :position          0
                         :database_position 0})))]
             ["t2/insert! with effective_type only set (no coercion)"
              (fn [table-id]
                (first (t2/insert-returning-pks!
                        :model/Field
                        {:table_id          table-id
                         :name              "ins_eff_only"
                         :display_name      "ins_eff_only"
                         :database_type     "NUMBER"
                         :base_type         :type/Number
                         :effective_type    :type/Integer
                         :position          0
                         :database_position 0})))]
             ["update-fields! sets effective_type to differ from base_type without coercion"
              (fn [table-id]
                (let [id (first (t2/insert-returning-pks!
                                 :model/Field
                                 {:table_id          table-id
                                  :name              "upd_eff"
                                  :display_name      "upd_eff"
                                  :database_type     "NUMBER"
                                  :base_type         :type/Number
                                  :effective_type    :type/Number
                                  :position          0
                                  :database_position 0}))]
                  (field/update-fields! [{:id id :effective_type :type/Text}])
                  id))]
             ["update-fields! clears coercion_strategy but leaves effective_type stale"
              (fn [table-id]
                (let [id (first (t2/insert-returning-pks!
                                 :model/Field
                                 {:table_id          table-id
                                  :name              "upd_clear_coerce"
                                  :display_name      "upd_clear_coerce"
                                  :database_type     "TEXT"
                                  :base_type         :type/Text
                                  :effective_type    :type/Number
                                  :coercion_strategy :Coercion/String->Float
                                  :position          0
                                  :database_position 0}))]
                  (field/update-fields! [{:id id :coercion_strategy nil}])
                  id))]
             ["update-fields! changes base_type but leaves effective_type stale"
              (fn [table-id]
                (let [id (first (t2/insert-returning-pks!
                                 :model/Field
                                 {:table_id          table-id
                                  :name              "upd_base"
                                  :display_name      "upd_base"
                                  :database_type     "TEXT"
                                  :base_type         :type/Text
                                  :effective_type    :type/Text
                                  :position          0
                                  :database_position 0}))]
                  (field/update-fields! [{:id id :base_type :type/Number}])
                  id))]
             ["update-fields! sets both effective_type AND coercion_strategy=nil to mismatched values"
              (fn [table-id]
                (let [id (first (t2/insert-returning-pks!
                                 :model/Field
                                 {:table_id          table-id
                                  :name              "upd_both"
                                  :display_name      "upd_both"
                                  :database_type     "NUMBER"
                                  :base_type         :type/Number
                                  :effective_type    :type/Number
                                  :position          0
                                  :database_position 0}))]
                  (field/update-fields! [{:id id :effective_type    :type/Text
                                          :coercion_strategy nil}])
                  id))]]]
      (testing label
        (mt/with-temp [:model/Database {db-id :id} {}
                       :model/Table {table-id :id} {:db_id db-id}]
          (let [field-id (op table-id)]
            (assert-coercion-effective-type-invariant! field-id label)))))))

(deftest update-fields-repairing-effective-types-statement-counts-do-not-grow-with-rows-test
  (mt/with-temp [:model/Database {db-id :id} {}
                 :model/Table    {table-id :id} {:db_id db-id}]
    (mt/with-model-cleanup [:model/Field]
      (let [fields  (fn [n]
                      (vec (for [_ (range n)]
                             (first (t2/insert-returning-pks! :model/Field {:table_id       table-id
                                                                            :name           (mt/random-name)
                                                                            :base_type      :type/Text
                                                                            :effective_type :type/Text
                                                                            :database_type "TEXT" :position 0 :database_position 0})))))
            counted (fn [ids]
                      (t2/update! (t2/table-name :model/Field) :id [:in (vec (take-nth 2 ids))] {:effective_type "type/Integer"})
                      (events.tu/statement-count! #(field/update-fields! (for [id ids] {:id id :description "x"}))))
            six     (fields 6)]
        (counted (fields 1))
        (is (= (counted (fields 2)) (counted six)))
        (testing "every Field without a coercion has its base type as effective type"
          (is (= #{:type/Text} (t2/select-fn-set :effective_type :model/Field :id [:in six]))))))))

(deftest update-fields-changing-a-nested-field-twice-test
  (testing "a Field that its JSON Field's unfolding wakes and that the same call also changes is changed twice"
    (mt/with-temp [:model/Database {db-id :id}     {}
                   :model/Table    {table-id :id}  {:db_id db-id}
                   :model/Field    {json-id :id}   {:table_id table-id :name "payload" :base_type :type/JSON
                                                    :json_unfolding false}
                   :model/Field    {nested-id :id} {:table_id table-id :name "kind" :base_type :type/Text
                                                    :effective_type :type/Text :nfc_path ["payload" "kind"]
                                                    :active false}]
      (field/update-fields! [{:id json-id :json_unfolding true}
                             {:id nested-id :base_type :type/Integer :active true}])
      (is (=? {:active true :base_type :type/Integer :effective_type :type/Integer}
              (t2/select-one :model/Field :id nested-id))))))

(deftest data-sensitivity-transform-round-trip-test
  (testing "data_sensitivity is stored as the enum string and read back as a keyword"
    (mt/with-temp [:model/Field {field-id :id} {:data_sensitivity :PII}]
      (is (= "PII" (t2/select-one-fn :data_sensitivity (t2/table-name :model/Field) :id field-id)))
      (is (= :PII (t2/select-one-fn :data_sensitivity :model/Field :id field-id)))))
  (testing "a field with no label reads nil and has no user-settings row"
    (mt/with-temp [:model/Field {field-id :id}]
      (is (nil? (t2/select-one-fn :data_sensitivity :model/Field :id field-id)))
      (is (not (t2/exists? :model/FieldUserSettings :field_id field-id))))))

(deftest fingerprint-origin-test
  (let [origin {:source :sample, :method :unspecified, :row-count 7, :collected-at "2026-01-02T03:04:05Z"}
        store! (fn [field-id stored]
                 (t2/update! (t2/table-name :model/Field) :id field-id {:fingerprint_origin stored}))]
    (mt/with-temp [:model/Field {a :id} {:name "a"}
                   :model/Field {b :id} {:name "b", :fingerprint_origin origin}]
      (testing "the origin is stored as JSON"
        (is (= {:source "sample", :method "unspecified", :row-count 7, :collected-at "2026-01-02T03:04:05Z"}
               (json/decode+kw (t2/select-one-fn :fingerprint_origin (t2/table-name :model/Field) :id b)))))
      (testing "the Field model does not return the origin"
        (is (not (contains? (t2/select-one :model/Field :id b) :fingerprint_origin))))
      (testing "fingerprint-origins reads it back with keywords, and has no entry for a Field with no origin"
        (is (= {b origin} (field/fingerprint-origins [a b]))))
      (testing "a key that this version does not name is dropped, whatever its value, and nothing is logged"
        (doseq [extra ["1" "\"x\"" "null" "{\"raw\":\"1=1\"}" "[\"raw\",\"1=1\"]" "[{\"k\":1}]"]
                :let  [stored (str "{\"source\":\"sample\",\"row-count\":7,\"later-key\":" extra "}")]]
          (store! a stored)
          (mt/with-log-messages-for-level [messages [metabase.warehouse-schema.models.field :warn]]
            (is (= {a {:source :sample, :row-count 7}, b origin} (field/fingerprint-origins [a b])) stored)
            (is (empty? (messages)) stored))))
      (testing "an origin that is not JSON, or whose named keys have values of the wrong kind, reads as unknown"
        (doseq [stored ["{not json"
                        "{\"source\":\"sample\",\"row-count\":\"many\"}"
                        "{\"source\":\"sample\",\"runs\":{\"raw\":\"1=1\"}}"
                        "{\"source\":5}"
                        "{\"method\":\"unspecified\"}"
                        "[1,2]"
                        "\"sample\""]]
          (store! a stored)
          (is (= {b origin} (field/fingerprint-origins [a b])) stored)))
      (testing "a write of an origin with a key that this version does not name is refused"
        (is (thrown? Exception (t2/update! :model/Field :id a {:fingerprint_origin (assoc origin :later-key 1)})))))))

(deftest data-sensitivity-user-setting-test
  (testing "user-set label is written to Field and recorded in its settings"
    (mt/with-temp [:model/Field {field-id :id :as field} {:data_sensitivity :PII}]
      (field-user-settings/upsert-field-user-settings! field {:data_sensitivity :PUBLIC})
      (is (= :PUBLIC (t2/select-one-fn :data_sensitivity :model/Field :id field-id)))
      (is (= :PUBLIC (t2/select-one-fn :data_sensitivity :model/FieldUserSettings :field_id field-id)))))
  (testing "upserting nil unsets label, clearing it on Field and dropping emptied settings"
    (mt/with-temp [:model/Field {field-id :id :as field} {:data_sensitivity :PII}]
      (field-user-settings/upsert-field-user-settings! field {:data_sensitivity :PUBLIC})
      (field-user-settings/upsert-field-user-settings! field {:data_sensitivity nil})
      (is (nil? (t2/select-one :model/FieldUserSettings :field_id field-id)))
      (is (nil? (t2/select-one-fn :data_sensitivity :model/Field :id field-id))))))

(deftest field-user-settings-write-field-row-test
  (mt/with-temp [:model/Field {edited-id :id :as edited} {:name              "sync_name"
                                                          :display_name      "Sync Name"
                                                          :description       "sync description"
                                                          :semantic_type     :type/Category
                                                          :base_type         :type/Text
                                                          :effective_type    :type/Text
                                                          :coercion_strategy nil}
                 :model/Field {plain-id :id} {:display_name "Plain"}]
    (field-user-settings/upsert-field-user-settings! edited {:display_name "User Name" :description nil :semantic_type nil})
    (testing "user values, user NULL included, are written to Field; rest of row is intact"
      (is (=? {:id edited-id :display_name "User Name" :description nil :semantic_type nil :base_type :type/Text
               :effective_type :type/Text :coercion_strategy nil :visibility_type :normal}
              (t2/select-one :model/Field :id edited-id)))
      (is (=? {:id plain-id :display_name "Plain"} (t2/select-one :model/Field :id plain-id))))
    (testing "settings record which columns user set"
      (is (=? {:display_name "User Name" :description nil :description_set true :semantic_type nil
               :semantic_type_set true :fk_target_field_id_set false}
              (t2/select-one :model/FieldUserSettings :field_id edited-id))))
    (testing "unsetting leaves Field as it is for sync to take over"
      (field-user-settings/unset-field-user-settings! edited [:display_name :description])
      (is (=? {:display_name "User Name" :description nil :semantic_type nil}
              (t2/select-one :model/Field :id edited-id))))
    (testing "coercion follows user's effective_type, and unsetting both leaves them for sync"
      (field-user-settings/upsert-field-user-settings! edited {:effective_type    :type/Integer
                                                               :coercion_strategy :Coercion/String->Integer})
      (is (=? {:effective_type :type/Integer :coercion_strategy :Coercion/String->Integer}
              (t2/select-one :model/Field :id edited-id)))
      (field-user-settings/unset-field-user-settings! edited [:effective_type :coercion_strategy])
      (is (=? {:effective_type :type/Integer :coercion_strategy :Coercion/String->Integer}
              (t2/select-one :model/Field :id edited-id))))))

(deftest deleting-field-settings-keeps-field-row-test
  (testing "deleting the settings leaves the Field as it is for sync to take over"
    (mt/with-temp [:model/Field {field-id :id :as field} {:name "sync_name" :semantic_type :type/Category}]
      (field-user-settings/upsert-field-user-settings! field {:semantic_type    :type/Email
                                                              :visibility_type  :sensitive
                                                              :display_name     "User Name"})
      (field-user-settings/delete-field-user-settings! (field-user-settings/ids-of-fields [field-id]))
      (is (=? {:semantic_type :type/Email :visibility_type :sensitive :display_name "User Name"}
              (t2/select-one :model/Field :id field-id)))
      (is (nil? (t2/select-one :model/FieldUserSettings :field_id field-id))))))

(deftest upsert-field-user-settings-flags-test
  (mt/with-temp [:model/Field {field-id :id :as field} {}
                 :model/Field {target-id :id} {}]
    (testing "only the flagged columns present in the settings are flagged"
      (field-user-settings/upsert-field-user-settings! field {:display_name "X" :semantic_type :type/FK :fk_target_field_id target-id})
      (is (=? {:display_name "X" :semantic_type :type/FK :fk_target_field_id target-id
               :description_set false :semantic_type_set true :fk_target_field_id_set true}
              (t2/select-one :model/FieldUserSettings :field_id field-id))))
    (testing "an explicit nil is recorded and flagged as set"
      (field-user-settings/upsert-field-user-settings! field {:description nil})
      (is (=? {:description nil :description_set true :semantic_type_set true}
              (t2/select-one :model/FieldUserSettings :field_id field-id))))
    (testing "unset-field-user-settings! drops the values and their flags"
      (field-user-settings/unset-field-user-settings! field [:semantic_type :fk_target_field_id :display_name])
      (is (=? {:display_name nil :semantic_type nil :fk_target_field_id nil
               :description_set true :semantic_type_set false :fk_target_field_id_set false}
              (t2/select-one :model/FieldUserSettings :field_id field-id))))
    (testing "dropping the last value deletes the row"
      (field-user-settings/unset-field-user-settings! field [:description])
      (is (nil? (t2/select-one :model/FieldUserSettings :field_id field-id))))
    (testing "an upsert that leaves no value behind creates no row"
      (field-user-settings/upsert-field-user-settings! field {:display_name nil})
      (is (nil? (t2/select-one :model/FieldUserSettings :field_id field-id))))
    (testing "keys outside the user-settable set are ignored"
      (field-user-settings/upsert-field-user-settings! field {:name "nope" :position 3})
      (is (nil? (:name (t2/select-one :model/FieldUserSettings :field_id field-id)))))))

(deftest deactivating-fk-target-unsets-user-fk-test
  (testing "retiring Field drops user-set FKs pointing at it and clears them on source Field"
    (mt/with-temp [:model/Field {target-id :id} {}
                   :model/Field {source-id :id :as source} {:semantic_type :type/Category}]
      (field-user-settings/upsert-field-user-settings! source {:semantic_type :type/FK :fk_target_field_id target-id})
      (field/update-fields! [{:id target-id :active false}])
      (is (nil? (t2/select-one :model/FieldUserSettings :field_id source-id)))
      (is (=? {:semantic_type nil :fk_target_field_id nil} (t2/select-one :model/Field :id source-id)))))
  (testing "retiring Field also drops a user-set FK semantic type whose target sync set"
    (mt/with-temp [:model/Field {target-id :id} {}
                   :model/Field {source-id :id :as source} {}]
      (field-user-settings/upsert-field-user-settings! source {:semantic_type :type/FK})
      (field/update-fields! [{:id source-id :fk_target_field_id target-id}])
      (field/update-fields! [{:id target-id :active false}])
      (is (not (t2/select-one-fn :semantic_type_set :model/FieldUserSettings :field_id source-id)))
      (is (=? {:semantic_type nil :fk_target_field_id nil} (t2/select-one :model/Field :id source-id)))))
  (testing "retiring Field keeps a user-set semantic type other than FK on a Field sync pointed at it"
    (mt/with-temp [:model/Field {target-id :id} {}
                   :model/Field {source-id :id :as source} {}]
      (field-user-settings/upsert-field-user-settings! source {:semantic_type :type/Category})
      (field/update-fields! [{:id source-id :fk_target_field_id target-id}])
      (field/update-fields! [{:id target-id :active false}])
      (is (=? {:semantic_type :type/Category :semantic_type_set true}
              (t2/select-one :model/FieldUserSettings :field_id source-id)))
      (is (=? {:semantic_type :type/Category :fk_target_field_id nil} (t2/select-one :model/Field :id source-id))))))

(deftest sync-base-type-change-keeps-fk-remapping-test
  (testing "A base type change written by sync keeps the foreign key target and external remapping of a Field"
    (mt/with-temp [:model/Database  {db-id :id}    {}
                   :model/Table     {products :id} {:db_id db-id :name "PRODUCTS"}
                   :model/Table     {orders :id}   {:db_id db-id :name "ORDERS"}
                   :model/Field     {pk-id :id}    {:table_id products :name "ID" :base_type :type/Integer
                                                    :semantic_type :type/PK}
                   :model/Field     {title-id :id} {:table_id products :name "TITLE" :base_type :type/Text}
                   :model/Field     {fk-id :id}    {:table_id orders :name "PRODUCT_ID" :base_type :type/Integer
                                                    :semantic_type :type/FK :fk_target_field_id pk-id}
                   :model/Dimension _              {:field_id fk-id :type :external :name "Product"
                                                    :human_readable_field_id title-id}]
      (sync.updates/update-field-unless-user-set! fk-id {:base_type           :type/BigInteger
                                                         :effective_type      :type/BigInteger
                                                         :coercion_strategy   nil
                                                         :fingerprint_version 0
                                                         :fingerprint         nil
                                                         :semantic_type       nil})
      (is (= pk-id (t2/select-one-fn :fk_target_field_id :model/Field :id fk-id)))
      (is (t2/exists? :model/Dimension :field_id fk-id :type "external")))))

(deftest sync-classification-keeps-internal-remapping-test
  (testing "A semantic type written by sync keeps the internal remapping of a Field"
    (mt/with-temp [:model/Database  {db-id :id}    {}
                   :model/Table     {table-id :id} {:db_id db-id :name "ORDERS"}
                   :model/Field     {field-id :id} {:table_id table-id :name "RATING" :base_type :type/Integer}
                   :model/Dimension _              {:field_id field-id :type :internal :name "Rating"}]
      (sync.updates/update-field-unless-user-set! field-id {:semantic_type :type/Score})
      (is (t2/exists? :model/Dimension :field_id field-id :type "internal")))))

(deftest upsert-after-concurrent-insert-updates-stored-row-test
  (testing "settings another writer inserts between the read and the insert are updated, not duplicated"
    (mt/with-temp [:model/Field {field-id :id :as field} {}]
      (t2/insert! :model/FieldUserSettings {:field_id field-id :description "Other Writer"})
      (let [reads    (atom 0)
            original (mt/original-fn #'warehouse-schema.db/field-user-settings)]
        (mt/with-dynamic-fn-redefs [warehouse-schema.db/field-user-settings (fn [id]
                                                                              (when (> (swap! reads inc) 1)
                                                                                (original id)))]
          (field-user-settings/upsert-field-user-settings! field {:display_name "User Name"})))
      (is (=? [{:description "Other Writer" :display_name "User Name"}]
              (t2/select :model/FieldUserSettings :field_id field-id)))
      (is (= "User Name" (t2/select-one-fn :display_name :model/Field :id field-id))))))

(defn- per-field-can-write?
  "The answer the per-field `:can_write` check of the advanced permissions gave: the Table of `field` loaded alone and
  its metadata permission asked."
  [field]
  (let [table (t2/select-one :model/Table :id (:table_id field))]
    (boolean (and (contains? (collection/remote-sync-writable-table-ids [table]) (:id table))
                  (data-perms/user-has-permission-for-tables? (data-perms/user-info api/*current-user-id*)
                                                              :perms/manage-table-metadata :yes
                                                              {(:table_id field) (:db_id table)})))))

(deftest can-write-statements-do-not-grow-with-fields-test
  (mt/when-ee-evailable
   (mt/with-temp [:model/Database {db-id :id} {}
                  :model/Table {managed :id} {:db_id db-id}
                  :model/Table {other :id} {:db_id db-id}
                  :model/PermissionsGroup pg {}]
     (let [field-ids (vec (for [i (range 6)]
                            (t2/insert-returning-pk! :model/Field {:table_id  (if (even? i) managed other)
                                                                   :name      (str "field_" i)
                                                                   :base_type :type/Integer
                                                                   :database_type "INTEGER"})))]
       (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group pg}])
       (data-perms/set-database-permission! pg db-id :perms/manage-table-metadata :no)
       (data-perms/set-table-permission! pg managed :perms/manage-table-metadata :yes)
       (mt/with-premium-features #{:advanced-permissions}
         (mt/with-test-user :rasta
           (let [fields  (mapv #(t2/select-one :model/Field :id %) field-ids)
                 hydrate (fn [n]
                           (t2/with-call-count [call-count]
                             (let [hydrated (doall (t2/hydrate (vec (take n fields)) :can_write))]
                               {:statements (call-count)
                                :values     (mapv :can_write hydrated)})))]
             (hydrate 1)
             (is (= (:statements (hydrate 2)) (:statements (hydrate 6))))
             (is (= [true false true false true false] (:values (hydrate 6))))
             (is (= (mapv per-field-can-write? fields) (:values (hydrate 6)))))))))))
