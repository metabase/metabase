(ns ^:mb/app-db-migrations-test metabase-enterprise.sandbox.upgrade-migration-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.sandbox.test-util :as met]
   [metabase-enterprise.sandbox.upgrade :as sandbox.upgrade]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.schema-migrations-test.impl :as impl]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- create-fixture!
  "Insert an admin, a database with two tables, and two sandboxes of one group, each reading an ordinary native card.
  Returns the ids."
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
        sandbox! (fn [table-id card-id]
                   (t2/insert-returning-pk! :sandboxes {:group_id group-id :table_id table-id :card_id card-id}))
        [first-table second-table] (mapv table! ["FIRST" "SECOND"])
        first-card  (card! "SELECT 1 AS X")
        second-card (card! "SELECT 2 AS X")]
    {:first-card     first-card
     :second-card    second-card
     :first-sandbox  (sandbox! first-table first-card)
     :second-sandbox (sandbox! second-table second-card)}))

(defn- sandbox-question-of? [card-id sandbox-id]
  (= sandbox-id (t2/select-one-fn :sandbox_id :report_card :id card-id)))

(deftest backfill-keeps-each-finished-conversion-test
  (testing "a backfill stopped during a conversion keeps every conversion that finished before it"
    (impl/test-migrations ["bkgnzj"] [migrate!]
      (let [{:keys [first-sandbox first-card second-sandbox second-card]} (create-fixture!)]
        (migrate!)
        (let [convert    (mt/original-fn #'sandbox.upgrade/convert-or-fail!)
              converting (atom [])
              stopped    (try
                           (mt/with-dynamic-fn-redefs [sandbox.upgrade/convert-or-fail!
                                                       (fn [sandbox]
                                                         (swap! converting conj (:id sandbox))
                                                         (when (= 2 (count @converting))
                                                           (throw (Error. "The node stopped")))
                                                         (convert sandbox))]
                             (met/convert-sandboxes!))
                           nil
                           (catch Error e
                             (ex-message e)))
              committed  (with-open [conn (.getConnection (mdb/data-source))]
                           (t2/select-fn->fn :id :card_id :conn conn :sandboxes))]
          (testing "the first sandbox was converted, and the backfill stopped during the second"
            (is (= [first-sandbox second-sandbox] @converting))
            (is (= "The node stopped" stopped)))
          (testing "the second sandbox still reads its ordinary card"
            (is (= second-card (committed second-sandbox))))
          (testing "the first sandbox's conversion is stored"
            (is (not= first-card (committed first-sandbox)))
            (is (sandbox-question-of? (committed first-sandbox) first-sandbox))))
        (testing "a backfill that is not stopped converts both sandboxes"
          (met/convert-sandboxes!)
          (is (sandbox-question-of? (t2/select-one-fn :card_id :sandboxes :id first-sandbox) first-sandbox))
          (is (sandbox-question-of? (t2/select-one-fn :card_id :sandboxes :id second-sandbox) second-sandbox)))))))
