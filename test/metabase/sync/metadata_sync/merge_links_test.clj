(ns metabase.sync.metadata-sync.merge-links-test
  (:require
   [clojure.test :refer :all]
   [metabase.sync.metadata-sync.links :as links]
   [metabase.sync.metadata-sync.merge :as merge]
   [metabase.sync.metadata-sync.merge-links :as merge-links]
   [metabase.sync.metadata-sync.tables :as tables]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(def ^:private everything [{:from nil :to nil}])

(def ^:private orders-entry
  {:schema "public" :name "orders"
   :fields [{:path ["id"] :base_type "type/Integer" :database_type "INT4"}
            {:path ["person_id"] :base_type "type/Integer" :database_type "INT4"}
            {:path ["seller_id"] :base_type "type/Integer" :database_type "INT4"}]})

(def ^:private people-entry
  {:schema "public" :name "people"
   :fields [{:path ["id"] :base_type "type/Integer" :database_type "INT4"}]})

(defn- merge-tables! [db-id]
  (merge/merge-tables! db-id {:covers everything
                              :tables (mapv #(assoc % :hash (tables/entry-hash %)) [orders-entry people-entry])}))

(defn- fk [field-name & {:as more}]
  (merge {:kind "fk" :field [field-name] :target {:schema "public" :table "people" :field ["id"]}} more))

(defn- links-entry [entry table-links]
  {:schema (:schema entry) :name (:name entry) :hash (links/links-hash table-links) :links table-links})

(defn- merge-links!
  ([db-id orders-links]
   (merge-links! db-id everything orders-links))
  ([db-id covers orders-links]
   (merge-links/merge-links! db-id {:covers covers
                                    :tables (if orders-links [(links-entry orders-entry orders-links)] [])})))

(defn- field-id [db-id table-name field-name]
  (t2/select-one-pk :model/Field
                    :table_id (t2/select-one-pk :model/Table :db_id db-id :name table-name)
                    :name field-name))

(defn- targets
  "The FK target of each Field of `orders`, by name, as the name of its target's Table."
  [db-id]
  (into {}
        (map (fn [{field-name :name target :fk_target_field_id}]
               [field-name (some->> target (t2/select-one-fn :table_id :model/Field :id)
                                    (t2/select-one-fn :name :model/Table :id))]))
        (t2/select :model/Field :table_id (t2/select-one-pk :model/Table :db_id db-id :name "orders"))))

(defn- links-hash [db-id table-name]
  (t2/select-one-fn :links_hash :model/MetadataSyncMergedHash
                    :table_id (t2/select-one-pk :model/Table :db_id db-id :name table-name)))

(deftest links-replace-the-fk-targets-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (merge-tables! db-id)
    (is (= {:link_tables_updated 1 :link_tables_cleared 0 :fks_changed 2}
           (merge-links! db-id [(fk "person_id") (fk "seller_id")])))
    (is (= {"id" nil "person_id" "people" "seller_id" "people"} (targets db-id)))
    (is (= (links/links-hash [(fk "person_id") (fk "seller_id")]) (links-hash db-id "orders")))
    (testing "a link that is gone is cleared"
      (is (= {:link_tables_updated 1 :link_tables_cleared 0 :fks_changed 1} (merge-links! db-id [(fk "person_id")])))
      (is (= {"id" nil "person_id" "people" "seller_id" nil} (targets db-id))))
    (testing "the same links again write nothing"
      (is (= {:link_tables_updated 0 :link_tables_cleared 0 :fks_changed 0} (merge-links! db-id [(fk "person_id")]))))
    (testing "a Table in the covered ranges with no entry loses its links and its links hash"
      (is (= {:link_tables_updated 0 :link_tables_cleared 1 :fks_changed 1} (merge-links! db-id nil)))
      (is (= {"id" nil "person_id" nil "seller_id" nil} (targets db-id)))
      (is (nil? (links-hash db-id "orders"))))))

(deftest a-link-to-a-missing-field-is-skipped-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (merge-tables! db-id)
    (merge-links! db-id [(fk "person_id") (fk "nope") (fk "seller_id" :target {:schema "public" :table "gone"
                                                                               :field ["id"]})])
    (is (= {"id" nil "person_id" "people" "seller_id" nil} (targets db-id)))
    (testing "and the hash is stored anyway"
      (is (some? (links-hash db-id "orders"))))))

(deftest a-table-that-was-not-merged-is-left-alone-test
  (mt/with-temp [:model/Database {db-id :id}  {}
                 :model/Table    {orders :id} {:db_id db-id :schema "public" :name "orders"}
                 :model/Field    _            {:table_id orders :name "person_id" :base_type :type/Integer}
                 :model/Table    {people :id} {:db_id db-id :schema "public" :name "people"}
                 :model/Field    _            {:table_id people :name "id" :base_type :type/Integer}]
    (is (=? {:link_tables_updated 0} (merge-links! db-id [(fk "person_id")])))
    (is (= {"person_id" nil} (targets db-id)))))

(deftest settings-follow-the-sender-on-a-table-that-is-not-published-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (merge-tables! db-id)
    (let [person-id (field-id db-id "orders" "person_id")]
      (merge-links! db-id [(fk "person_id" :user_set true)])
      (is (=? {:fk_target_field_id (field-id db-id "people" "id") :fk_target_field_id_set true}
              (t2/select-one :model/FieldUserSettings :field_id person-id)))
      (testing "a link that a user no longer set is no longer marked"
        (merge-links! db-id [(fk "person_id")])
        (is (= 0 (t2/count :model/FieldUserSettings :field_id person-id)))
        (is (= {"id" nil "person_id" "people" "seller_id" nil} (targets db-id)))))))

(deftest a-user-set-fk-on-a-published-table-stays-test
  (mt/with-temp [:model/Database   {db-id :id}  {}
                 :model/Collection {synced :id} {:name "Synced" :is_remote_synced true :location "/"}]
    (merge-tables! db-id)
    (let [orders-id (t2/select-one-pk :model/Table :db_id db-id :name "orders")
          seller-id (field-id db-id "orders" "seller_id")
          people-id (field-id db-id "people" "id")]
      (t2/insert! :model/TableUserSettings {:table_id orders-id :is_published true :collection_id synced})
      (t2/insert! :model/FieldUserSettings {:field_id seller-id :fk_target_field_id people-id
                                            :fk_target_field_id_set true})
      (t2/update! :model/Field :id seller-id {:fk_target_field_id people-id})
      (merge-links! db-id [(fk "id" :user_set true) (fk "person_id")])
      (testing "an FK that the receiver marks as set stays"
        (is (= "people" (get (targets db-id) "seller_id"))))
      (testing "an FK that only the sender marks as set is not copied"
        (is (nil? (get (targets db-id) "id"))))
      (testing "an FK that no user set is copied"
        (is (= "people" (get (targets db-id) "person_id"))))
      (testing "no settings row is written"
        (is (= 1 (t2/count :model/FieldUserSettings
                           :field_id [:in (t2/select-pks-vec :model/Field :table_id orders-id)])))))))

(deftest a-link-to-a-retired-table-is-set-when-the-table-comes-back-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (merge-tables! db-id)
    (merge/merge-tables! db-id {:covers everything
                                :tables [(assoc orders-entry :hash (tables/entry-hash orders-entry))]})
    (is (false? (t2/select-one-fn :active :model/Table :db_id db-id :name "people")))
    (merge-links! db-id [(fk "person_id")])
    (merge-tables! db-id)
    (is (true? (t2/select-one-fn :active :model/Table :db_id db-id :name "people")))
    (testing "the stored links hash does not claim a link that the merge skipped"
      (is (not= (links/links-hash [(fk "person_id")]) (links-hash db-id "orders"))))
    (testing "the same links merged again while the target is retired change nothing, so they count as no update"
      (t2/update! :model/Table :db_id db-id :name "people" {:active false})
      (is (= {:link_tables_updated 0 :link_tables_cleared 0 :fks_changed 0}
             (merge-links! db-id [(fk "person_id")])))
      (t2/update! :model/Table :db_id db-id :name "people" {:active true}))
    (testing "the same links merged again set the FK target"
      (merge-links! db-id [(fk "person_id")])
      (is (= "people" (get (targets db-id) "person_id"))))))
