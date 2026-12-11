(ns metabase-enterprise.sandbox.models.sandbox-questions-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.sandbox.models.sandbox :as sandbox]
   [metabase.collections.core :as collections]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.documents.models.document :as document]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.queries.models.card :as card]
   [metabase.queries.test-util :as queries.tu]
   [metabase.test :as mt]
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
