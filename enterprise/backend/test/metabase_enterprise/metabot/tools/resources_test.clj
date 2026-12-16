(ns metabase-enterprise.metabot.tools.resources-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.audit-app.audit-test :as audit-test]
   [metabase-enterprise.sandbox.test-util :as sandbox.tu]
   [metabase.audit-app.core :as audit]
   [metabase.metabot.tools.core :as tools]
   [metabase.metabot.tools.resources :as read-resource]
   [metabase.metabot.tools.shared.content-store :as shared.content-store]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(defn- read-outcomes
  "`{uri -> :ok or :failed}` for reading each of `uris`, as `POST /v1/read-resource` reads them."
  [uris]
  (tools/with-batched-entries read-resource/read-resource-tool {:uris (vec uris)}
    {:tool-names #{"read_resource" "search"}} nil
    (fn [entries]
      (into {} (map (fn [{:keys [item failed?]}] [(:uri item) (if failed? :failed :ok)])) entries))))

(defn- read-content
  "The structured output of reading `uri`, or nil when the read fails."
  [uri]
  (tools/with-batched-entries read-resource/read-resource-tool {:uris [uri]}
    {:tool-names #{"read_resource" "search"}} nil
    (fn [[{:keys [failed? structured-output]}]]
      (when-not failed? structured-output))))

(defn- can-read-database?
  [db-id]
  (mi/can-read? (t2/hydrate (t2/select-one :model/Database :id db-id) :can_read)))

(defn- table-model
  "A model on the table with `table-id` in the Database with `db-id`. The audit Database takes no native card."
  [db-id table-id]
  {:type :model :database_id db-id :table_id table-id
   :dataset_query {:database db-id :type :query :query {:source-table table-id}}})

(deftest runnable-card-on-the-audit-database-is-refused-test
  (testing "a card on the audit Database stays refused, even when the user could run it"
    (audit-test/with-audit-db-restoration!
      (mt/with-temp [:model/Database {plain-db-id :id}    {}
                     :model/Table    {audit-table-id :id} {:db_id audit/audit-db-id :name "T"}
                     :model/Field    _                    {:table_id audit-table-id :name "ID" :base_type :type/Integer}
                     :model/Table    {plain-table-id :id} {:db_id plain-db-id :name "T"}
                     :model/Field    _                    {:table_id plain-table-id :name "ID" :base_type :type/Integer}
                     :model/Card     {audit-card-id :id}  (table-model audit/audit-db-id audit-table-id)
                     :model/Card     {control-id :id}     (table-model plain-db-id plain-table-id)]
        (mt/with-no-data-perms-for-all-users!
          (mt/with-test-user :rasta
            (is (not-any? can-read-database? [audit/audit-db-id plain-db-id])
                "precondition: neither Database is readable")
            (mt/with-dynamic-fn-redefs [shared.content-store/card-sources-accessible? (constantly true)]
              (is (= {(str "metabase://model/" audit-card-id) :failed
                      (str "metabase://model/" control-id)    :ok}
                     (read-outcomes [(str "metabase://model/" audit-card-id)
                                     (str "metabase://model/" control-id)]))
                  "the control differs only in that its Database is not the audit Database"))))))))

(defn- field-names
  "The names of the fields that reading `uri` lists."
  [uri]
  (set (map :name (:fields (read-content uri)))))

(defn- sandboxed-reads!
  "What rasta reads of a bare model on VENUES, under a sandbox on VENUES that hides PRICE, with `create-queries` on
  VENUES: the field names of `model/{id}/fields`, and the outcomes of `model/{id}/fields/{name}` and
  `model/{id}/fields/{price}`."
  [create-queries]
  (sandbox.tu/do-with-gtaps-for-user!
   (fn [] {:gtaps {:venues {:query (sandbox.tu/restricted-column-query (mt/id))}}})
   :rasta
   (fn [group]
     (perms/set-table-permission! group (mt/id :venues) :perms/create-queries create-queries)
     (mt/with-temp [:model/Card {model-id :id} {:name "Venues model" :type :model :database_id (mt/id)
                                                :table_id (mt/id :venues)
                                                :dataset_query {:database (mt/id) :type :query
                                                                :query {:source-table (mt/id :venues)}}}]
       (let [field-uri #(str "metabase://model/" model-id "/fields/" (mt/id :venues %))]
         {:database-readable? (can-read-database? (mt/id))
          :fields             (field-names (str "metabase://model/" model-id "/fields"))
          :name-values        (get (read-outcomes [(field-uri :name)]) (field-uri :name))
          :price-values       (get (read-outcomes [(field-uri :price)]) (field-uri :price))
          :admin-fields       (mt/with-test-user :crowberto
                                (field-names (str "metabase://model/" model-id "/fields")))})))))

(deftest sandboxed-user-reads-widened-card-fields-test
  (testing "a sandboxed user who cannot read the database reads a model as one who can: the sandbox still hides PRICE"
    (let [readable   (sandboxed-reads! :query-builder)
          unreadable (sandboxed-reads! :no)]
      (testing "baseline: with create-queries, the database is readable"
        (is (true? (:database-readable? readable))))
      (testing "precondition: without create-queries, the database is not readable"
        (is (false? (:database-readable? unreadable))))
      (testing "baseline: the sandbox hides PRICE from the field list and its values"
        (is (= #{"ID" "NAME" "CATEGORY_ID"} (:fields readable)))
        (is (= :ok (:name-values readable)))
        (is (= :failed (:price-values readable))))
      (testing "an admin sees PRICE"
        (is (contains? (:admin-fields unreadable) "PRICE")))
      (is (= (dissoc readable :database-readable?)
             (dissoc unreadable :database-readable?))))))
