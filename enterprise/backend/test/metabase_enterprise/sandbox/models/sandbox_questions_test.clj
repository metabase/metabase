(ns metabase-enterprise.sandbox.models.sandbox-questions-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.sandbox.api.column-filter :as col-filter]
   [metabase-enterprise.sandbox.models.sandbox :as sandbox]
   [metabase.collections.core :as collections]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.documents.models.document :as document]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.queries.models.card :as card]
   [metabase.queries.test-util :as queries.tu]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.warehouse-schema.table :as schema.table]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]))

(defn- create-card!
  [props]
  (:id (first (card/create-cards! [(merge {:creator_id             (mt/user->id :crowberto)
                                           :database_id            (mt/id)
                                           :display                :table
                                           :visualization_settings {}
                                           :name                   (mt/random-name)
                                           :dataset_query          (queries.tu/venues-query)}
                                          props)]))))

(defn- create-sandbox-question!
  [sandbox-id]
  (create-card! {:collection_id (collections/sandbox-questions-collection-id)
                 :sandbox_id    sandbox-id}))

(defn- do-with-sandbox!
  [f]
  (mt/with-model-cleanup [:model/Sandbox :model/Card :model/PermissionsGroup]
    (let [group-id   (:id (first (t2/insert-returning-instances! :model/PermissionsGroup {:name (mt/random-name)})))
          sandbox-id (t2/insert-returning-pk! :model/Sandbox {:group_id group-id :table_id (mt/id :venues)})
          snapshot   (create-sandbox-question! sandbox-id)
          top        (create-card! {:collection_id (collections/sandbox-questions-collection-id)
                                    :sandbox_id    sandbox-id
                                    :dataset_query (let [mp (mt/metadata-provider)]
                                                     (lib/query mp (lib.metadata/card mp snapshot)))})]
      (t2/update! :model/Sandbox :id sandbox-id {:card_id top})
      (f {:group group-id :sandbox sandbox-id :top top :snapshot snapshot}))))

(defn- exists? [model id]
  (t2/exists? model :id id))

(deftest deleting-a-sandbox-deletes-its-sandbox-questions-test
  (do-with-sandbox!
   (fn [{other-sandbox :sandbox other-top :top}]
     (doseq [[label delete!] {"with its write function" (fn [{:keys [sandbox]}] (sandbox/delete-sandboxes! [sandbox]))
                              "through the API"          (fn [{:keys [sandbox]}]
                                                           (mt/with-premium-features #{:sandboxes}
                                                             (mt/user-http-request :crowberto :delete 204 (str "mt/gtap/" sandbox))))
                              "with its group"           (fn [{:keys [group]}] (perms-group/delete-permissions-groups! [group]))}]
       (testing label
         (do-with-sandbox!
          (fn [{:keys [sandbox top snapshot] :as ids}]
            (delete! ids)
            (is (not (exists? :model/Sandbox sandbox)))
            (is (not (exists? :model/Card top)))
            (is (not (exists? :model/Card snapshot)))
            (testing "the sandbox questions of another sandbox stay"
              (is (exists? :model/Sandbox other-sandbox))
              (is (exists? :model/Card other-top))))))))))

(deftest deleting-a-database-deletes-its-sandboxes-and-their-questions-test
  (mt/with-temp [:model/Database {db-id :id} {}
                 :model/Table    {table-id :id} {:db_id db-id}]
    (mt/with-model-cleanup [:model/Sandbox :model/Card :model/PermissionsGroup]
      (let [group-id   (:id (first (t2/insert-returning-instances! :model/PermissionsGroup {:name (mt/random-name)})))
            sandbox-id (t2/insert-returning-pk! :model/Sandbox {:group_id group-id :table_id table-id})
            question   (create-card! {:database_id   db-id
                                      :dataset_query (lib/native-query (lib-be/application-database-metadata-provider db-id) "SELECT 1")
                                      :collection_id (collections/sandbox-questions-collection-id)
                                      :sandbox_id    sandbox-id})]
        (t2/update! :model/Sandbox :id sandbox-id {:card_id question})
        (database/delete-databases! [db-id])
        (is (not (exists? :model/Database db-id)))
        (is (not (exists? :model/Sandbox sandbox-id)))
        (is (not (exists? :model/Card question)))))))

(defn- sandbox-stays
  [sandbox-id card-id delete!]
  (is (thrown? Exception (delete!)))
  (is (exists? :model/Sandbox sandbox-id))
  (is (= card-id (t2/select-one-fn :card_id :model/Sandbox :id sandbox-id))))

(deftest deleting-a-top-sandbox-question-is-refused-test
  (do-with-sandbox!
   (fn [{:keys [sandbox top]}]
     (testing "with the write function of Cards"
       (is (thrown-with-msg? clojure.lang.ExceptionInfo #"sandbox"
                             (card/delete-cards! [top])))
       (sandbox-stays sandbox top #(card/delete-cards! [top])))
     (testing "through the API, as an admin"
       (mt/user-http-request :crowberto :delete 400 (str "card/" top))
       (is (exists? :model/Sandbox sandbox))))))

(deftest no-delete-of-a-card-dashboard-or-document-removes-a-sandbox-test
  (testing "a Sandbox whose card is an ordinary question, as before the upgrade converts it"
    (doseq [[label card-props delete!]
            [["deleting the card" {} (fn [_card-id {:keys [card]}] (card/delete-cards! [card]))]
             ["deleting its dashboard" {:dashboard true} (fn [_ {:keys [dashboard]}] (dashboard/delete-dashboards! [dashboard]))]
             ["deleting its document" {:document true} (fn [_ {:keys [document]}] (document/delete-documents! [document]))]]]
      (testing label
        (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                       :model/Document  {document-id :id} {}]
          (mt/with-model-cleanup [:model/Sandbox :model/Card :model/PermissionsGroup]
            (let [card-id    (create-card! (cond-> {}
                                             (:dashboard card-props) (assoc :dashboard_id dashboard-id)
                                             (:document card-props)  (assoc :document_id document-id)))
                  group-id   (:id (first (t2/insert-returning-instances! :model/PermissionsGroup {:name (mt/random-name)})))
                  sandbox-id (t2/insert-returning-pk! :model/Sandbox {:group_id group-id
                                                                      :table_id (mt/id :venues)
                                                                      :card_id  card-id})]
              (sandbox-stays sandbox-id card-id #(delete! card-id {:card card-id :dashboard dashboard-id :document document-id})))))))))

(deftest failed-sandbox-omits-fields-from-database-and-fk-endpoints-test
  (mt/with-premium-features #{:sandboxes}
    (mt/with-no-data-perms-for-all-users!
      (mt/with-user-in-groups [group {:name (mt/random-name)}
                               user  [group]]
        (mt/with-temp [:model/Sandbox _ {:group_id        (:id group)
                                         :table_id        (mt/id :venues)
                                         :card_id         nil
                                         :upgrade_failure {:reason :missing-snippet :message "failed"}}]
          (data-perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
          (data-perms/set-database-permission! group (mt/id) :perms/create-queries :query-builder)
          (testing "control: query_metadata returns 0 fields for failed sandbox"
            (let [qm (mt/user-http-request user :get 200 (str "table/" (mt/id :venues) "/query_metadata"))]
              (is (empty? (:fields qm)))))
          (testing "GET /api/database/:id/fields omits failed-sandbox table fields"
            (let [fields (mt/user-http-request user :get 200 (str "database/" (mt/id) "/fields"))]
              (is (seq (filter #(= "CHECKINS" (:table_name %)) fields)))
              (is (empty? (filter #(= "VENUES" (:table_name %)) fields)))))
          (testing "GET /api/database/:id/idfields omits failed-sandbox table PKs"
            (let [idfields (mt/user-http-request user :get 200 (str "database/" (mt/id) "/idfields"))]
              (is (seq (filter #(= (mt/id :checkins) (:table_id %)) idfields)))
              (is (empty? (filter #(= (mt/id :venues) (:table_id %)) idfields)))))
          (testing "GET /api/table/:id/fks omits incoming FKs on failed-sandbox table"
            (let [fks (mt/user-http-request user :get 200 (str "table/" (mt/id :venues) "/fks"))]
              (is (empty? fks)))))))))

(deftest conflicting-failed-and-working-sandboxes-fail-closed-in-column-filter-test
  (mt/with-premium-features #{:sandboxes}
    (mt/with-no-data-perms-for-all-users!
      (mt/with-user-in-groups [g-working {:name (mt/random-name)}
                               g-failed  {:name (mt/random-name)}
                               user      [g-working g-failed]]
        (mt/with-model-cleanup [:model/Sandbox :model/Card]
          (let [mp        (mt/metadata-provider)
                three-col (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                              (lib/with-fields [(lib.metadata/field mp (mt/id :venues :id))
                                                (lib.metadata/field mp (mt/id :venues :name))
                                                (lib.metadata/field mp (mt/id :venues :category_id))]))
                sb-work   (t2/insert-returning-pk! :model/Sandbox {:group_id (:id g-working)
                                                                   :table_id (mt/id :venues)})
                top       (create-card! {:collection_id   (collections/sandbox-questions-collection-id)
                                         :sandbox_id      sb-work
                                         :dataset_query   three-col
                                         :result_metadata (:result_metadata
                                                           (mt/card-with-source-metadata-for-query three-col))})
                _         (t2/update! :model/Sandbox :id sb-work {:card_id top})
                sb-fail   (t2/insert-returning-pk! :model/Sandbox {:group_id        (:id g-failed)
                                                                   :table_id        (mt/id :venues)
                                                                   :card_id         nil
                                                                   :upgrade_failure {:reason  :missing-snippet
                                                                                     :message "failed"}})
                work-row  (t2/select-one :model/Sandbox :id sb-work)
                fail-row  (t2/select-one :model/Sandbox :id sb-fail)]
            (doseq [g [g-working g-failed]]
              (data-perms/set-database-permission! g (mt/id) :perms/view-data :unrestricted)
              (data-perms/set-database-permission! g (mt/id) :perms/create-queries :query-builder))
            (testing "control: working sandbox alone exposes its 3 columns"
              (mt/with-current-user (:id user)
                (mt/with-dynamic-fn-redefs [perms/sandboxes-for-user (constantly [work-row])]
                  (let [cards (col-filter/find-sandbox-source-cards #{(mt/id :venues)})
                        qm    (schema.table/fetch-table-query-metadata (mt/id :venues) {})]
                    (is (= 3 (count (:result_metadata (get cards (mt/id :venues))))))
                    (is (= #{"ID" "NAME" "CATEGORY_ID"}
                           (set (map (comp u/upper-case-en :name) (:fields qm)))))))))
            (doseq [[label order] [["failed then working" [fail-row work-row]]
                                   ["working then failed" [work-row fail-row]]]]
              (testing label
                (mt/with-current-user (:id user)
                  (mt/with-dynamic-fn-redefs [perms/sandboxes-for-user (constantly order)]
                    (let [cards (col-filter/find-sandbox-source-cards #{(mt/id :venues)})
                          qm    (schema.table/fetch-table-query-metadata (mt/id :venues) {})]
                      (is (empty? (:result_metadata (get cards (mt/id :venues)))))
                      (is (empty? (:fields qm))))))))))))))
