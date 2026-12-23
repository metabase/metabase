(ns ^:mb/app-db-migrations-test metabase-enterprise.sandbox.downgrade-migration-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.sandbox.test-util :as met]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.liquibase :as liquibase]
   [metabase.app-db.liquibase.rollback :as rollback]
   [metabase.app-db.liquibase.versions :as versions]
   [metabase.app-db.schema-migrations-test.impl :as impl]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- latest-deployment []
  (with-open [conn (.getConnection (mdb/data-source))]
    (liquibase/with-liquibase [liquibase conn]
      (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase)))))))

(defn- roll-back-to! [deployment-id]
  (with-open [conn (.getConnection (mdb/data-source))]
    (liquibase/with-liquibase [liquibase conn]
      (rollback/rollback-to-deployment! conn liquibase deployment-id))))

(defn- view-data-values
  [group-id table-id]
  (into #{}
        (comp (filter #(contains? #{nil table-id} (:table_id %))) (map :perm_value))
        (t2/select :data_permissions :group_id group-id :perm_type "perms/view-data")))

(deftest downgrade-before-rollback-test
  (testing "rolling back the sandbox-question changesets downgrades every sandbox first"
    (impl/test-migrations ["bkgnzj"] [migrate!]
      (let [user-id   (t2/insert-returning-pk! :core_user {:first_name    "Test"
                                                           :last_name     "Owner"
                                                           :email         "downgrade-owner@test.com"
                                                           :entity_id     (u/generate-nano-id)
                                                           :date_joined   [:now]
                                                           :is_superuser  true
                                                           :password      "password"
                                                           :password_salt "salt"})
            db-id     (t2/insert-returning-pk! :metabase_database {:name       "DB"
                                                                   :engine     "h2"
                                                                   :created_at [:now]
                                                                   :updated_at [:now]
                                                                   :details    "{}"})
            table!    (fn [table-name]
                        (t2/insert-returning-pk! :metabase_table {:db_id      db-id
                                                                  :name       table-name
                                                                  :created_at [:now]
                                                                  :updated_at [:now]
                                                                  :active     true}))
            group-id  (t2/insert-returning-pk! :permissions_group {:name "Sandboxed" :entity_id (u/generate-nano-id)})
            ;; a raw row, whose query is legacy MBQL as rows stored before the upgrade hold it
            card!     (fn [sql]
                        (t2/insert-returning-pk! :report_card {:name                   "Card"
                                                               :entity_id              (u/generate-nano-id)
                                                               :display                "table"
                                                               :dataset_query          (json/encode {:database db-id
                                                                                                     :type     "native"
                                                                                                     :native   {:query sql}})
                                                               :visualization_settings "{}"
                                                               :creator_id             user-id
                                                               :database_id            db-id
                                                               :created_at             [:now]
                                                               :updated_at             [:now]}))
            [same-table changed-table deleted-table attribute-table] (mapv table! ["SAME" "CHANGED" "DELETED" "ATTRIBUTES"])
            same      (card! "SELECT 1 AS X")
            changed   (card! "SELECT 2 AS X")
            deleted   (card! "SELECT 3 AS X")
            sandbox!  (fn [table-id card-id]
                        (t2/insert-returning-pk! :sandboxes {:group_id group-id :table_id table-id :card_id card-id}))
            _         (t2/insert! :data_permissions {:group_id group-id :perm_type "perms/view-data"
                                                     :db_id db-id :perm_value "unrestricted"})
            same-sandbox      (sandbox! same-table same)
            changed-sandbox   (sandbox! changed-table changed)
            deleted-sandbox   (sandbox! deleted-table deleted)
            attribute-sandbox (sandbox! attribute-table nil)
            boundary          (latest-deployment)]
        (migrate!)
        (met/convert-sandboxes!)
        (testing "the upgrade converted the three sandboxes with a card"
          (is (= 3 (t2/count :report_card :sandbox_id [:not= nil]))))
        (t2/update! :report_card :id changed {:dataset_query (json/encode {:database db-id
                                                                           :type     "native"
                                                                           :native   {:query "SELECT 20 AS X"}})})
        (t2/delete! :report_card :id deleted)
        (roll-back-to! boundary)
        (testing "the schema is rolled back"
          (is (not (t2/exists? :collection :namespace "sandbox-questions")))
          (is (not-any? #(contains? (t2/select-one :report_card :id same) %) [:sandbox_id :source_question_id]))
          (is (not (contains? (t2/select-one :sandboxes :id same-sandbox) :upgrade_failure))))
        (testing "the unchanged sandbox reads its source question again"
          (is (= same (t2/select-one-fn :card_id :sandboxes :id same-sandbox))))
        (testing "the other sandboxes are removed, and their group is blocked on their tables"
          (is (not (t2/exists? :sandboxes :id [:in [changed-sandbox deleted-sandbox]])))
          (is (= #{"blocked"} (view-data-values group-id changed-table)))
          (is (= #{"blocked"} (view-data-values group-id deleted-table))))
        (testing "the group keeps its access to the tables whose sandbox stays"
          (is (= #{"unrestricted"} (view-data-values group-id same-table)))
          (is (t2/exists? :sandboxes :id attribute-sandbox)))
        (testing "no sandbox question remains, and the original questions do"
          (is (= #{same changed} (set (t2/select-pks-set :report_card)))))))))

(defn- create-fixture!
  "Insert an admin, a database with two tables, a group with view-data on the database, and two sandboxes of that
  group, each reading an ordinary native card. Returns the ids."
  []
  (let [user-id  (t2/insert-returning-pk! :core_user {:first_name    "Test"
                                                      :last_name     "Owner"
                                                      :email         (str (u/generate-nano-id) "@test.com")
                                                      :entity_id     (u/generate-nano-id)
                                                      :date_joined   [:now]
                                                      :is_superuser  true
                                                      :password      "password"
                                                      :password_salt "salt"})
        db-id    (t2/insert-returning-pk! :metabase_database {:name       "DB"
                                                              :engine     "h2"
                                                              :created_at [:now]
                                                              :updated_at [:now]
                                                              :details    "{}"})
        table!   (fn [table-name]
                   (t2/insert-returning-pk! :metabase_table {:db_id      db-id
                                                             :name       table-name
                                                             :created_at [:now]
                                                             :updated_at [:now]
                                                             :active     true}))
        group-id (t2/insert-returning-pk! :permissions_group {:name "Sandboxed" :entity_id (u/generate-nano-id)})
        ;; a raw row, whose query is legacy MBQL as rows stored before the upgrade hold it
        card!    (fn [sql]
                   (t2/insert-returning-pk! :report_card {:name                   "Card"
                                                          :entity_id              (u/generate-nano-id)
                                                          :display                "table"
                                                          :dataset_query          (json/encode {:database db-id
                                                                                                :type     "native"
                                                                                                :native   {:query sql}})
                                                          :visualization_settings "{}"
                                                          :creator_id             user-id
                                                          :database_id            db-id
                                                          :created_at             [:now]
                                                          :updated_at             [:now]}))
        [first-table second-table] (mapv table! ["FIRST" "SECOND"])
        first-card  (card! "SELECT 1 AS X")
        second-card (card! "SELECT 2 AS X")
        sandbox!    (fn [table-id card-id]
                      (t2/insert-returning-pk! :sandboxes {:group_id group-id :table_id table-id :card_id card-id}))]
    (t2/insert! :data_permissions {:group_id group-id :perm_type "perms/view-data" :db_id db-id
                                   :perm_value "unrestricted"})
    {:db-id          db-id
     :first-card     first-card
     :second-card    second-card
     :first-sandbox  (sandbox! first-table first-card)
     :second-sandbox (sandbox! second-table second-card)}))

(defn- stored-state []
  {:sandboxes (t2/select-fn-vec (juxt :id :card_id) :sandboxes {:order-by [[:id :asc]]})
   :view-data (t2/select-fn-set (juxt :table_id :perm_value) :data_permissions :perm_type "perms/view-data")
   :cards     (t2/select-pks-set :report_card)})

(defn- sandbox-question-of? [card-id sandbox-id]
  (= sandbox-id (t2/select-one-fn :sandbox_id :report_card :id card-id)))

(deftest failed-migrate-down-leaves-sandboxes-unchanged-test
  (testing "a migrate down that fails after the sandbox downgrade step leaves the sandboxes and their sandbox questions as they were"
    (impl/test-migrations ["bkgnzj"] [migrate!]
      (let [{:keys [db-id second-card]} (create-fixture!)
            boundary                    (latest-deployment)]
        (migrate!)
        (met/convert-sandboxes!)
        (t2/update! :report_card :id second-card {:dataset_query (json/encode {:database db-id
                                                                               :type     "native"
                                                                               :native   {:query "SELECT 20 AS X"}})})
        (let [before        (stored-state)
              converted?    (every? (fn [[sandbox-id card-id]] (sandbox-question-of? card-id sandbox-id))
                                    (:sandboxes before))
              ;; methods run in the order of their names, so this one runs after the sandbox downgrade
              later-step    :zzz/fail-after-sandbox-downgrade
              downgraded    (atom nil)
              thrown        (try
                              (.addMethod ^clojure.lang.MultiFn mdb/before-rollback! later-step
                                          (fn [_hook-name _changeset-ids]
                                            (reset! downgraded (stored-state))
                                            (throw (ex-info "A later rollback step failed" {}))))
                              (mt/with-dynamic-fn-redefs [rollback/rollback-major-version!
                                                          (fn [conn lb _force? & _]
                                                            (rollback/rollback-to-deployment! conn lb boundary))]
                                (mdb/migrate! (mdb/data-source) :down))
                              nil
                              (catch Exception e
                                (ex-message e))
                              (finally
                                (remove-method mdb/before-rollback! later-step)))]
          (testing "the migrate down failed and the schema is still the new one"
            (is (= "A later rollback step failed" thrown))
            (is (t2/exists? :collection :namespace "sandbox-questions")))
          (testing "both sandboxes read their sandbox questions before the migrate down"
            (is converted?))
          (testing "the downgrade had changed the sandboxes when the later step failed"
            (is (not= before @downgraded)))
          (is (= before (stored-state))))))))
