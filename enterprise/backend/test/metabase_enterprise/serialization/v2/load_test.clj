(ns metabase-enterprise.serialization.v2.load-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.serialization.v2.load-test]}}}}}}
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase-enterprise.serialization.v2.extract :as serdes.extract]
   [metabase-enterprise.serialization.v2.ingest :as serdes.ingest]
   [metabase-enterprise.serialization.v2.load :as serdes.load]
   [metabase-enterprise.serialization.v2.storage :as serdes.storage]
   [metabase-enterprise.serialization.v2.storage.files :as serdes.storage.files]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.settings :as ws.settings]
   [metabase.actions.models :as action]
   [metabase.actions.schema :as actions.schema]
   [metabase.collections.models.collection :as collection]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.search.core :as search]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.settings.core :as setting]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.users.models.user]
   [metabase.util :as u]
   [metabase.util.humanization :as u.humanization]
   [metabase.util.json :as json]
   [metabase.util.match :as match]
   [metabase.util.yaml :as yaml]
   [metabase.warehouses.schema :as warehouses.schema]
   [metabase.warehouses.serialization :as warehouses.serialization]
   [toucan2.core :as t2]))

(comment metabase.users.models.user/keep-me)

;; `reindex!` below is ok in a parallel test since it's not actually executing anything.
;; Many tests here use the H2 test-data database (Card defaults), so we keep the H2 guard off
;; and extract with `:include-h2?` (production keeps it filtered).
(use-fixtures :each (fn [thunk]
                      (mt/with-dynamic-fn-redefs [search/reindex! (constantly nil)
                                                  warehouses.serialization/assert-not-h2! (constantly nil)]
                        (thunk))))

(defn- by-model [entities model-name]
  (filter #(-> % :serdes/meta last :model (= model-name))
          entities))

(defn- ids-by-model [entities model-name]
  (->> (by-model entities model-name)
       (map (comp second serialization/key-of))
       set))

(defn- extract-where
  "The exported `model-name` entities whose `column` is one of `ids`."
  [model-name column ids]
  (let [model (keyword "model" model-name)]
    (into [] (serialization/export model (t2/select model column [:in ids])))))

;;; WARNING for test authors: [[extract/extract]] returns a lazy reducible value. To make sure you don't
;;; confound your tests with data from your dev appdb, remember to eagerly
;;; `(into [] (extract/extract ...))` in these tests.

(defn- cause-chain-messages
  "Messages of `e` and every exception beneath it, skipping any that have none."
  [e]
  ;; `keep`, not `map` - an exception with a nil message would NPE the callers' `re-find` and hide the real failure
  (into [] (keep ex-message) (take-while some? (iterate ex-cause e))))

(defn- load-failure-messages!
  "Loads `ingestion`, expecting it to throw, and returns the thrown exception's cause-chain messages."
  [ingestion]
  (try
    (serdes.load/load-metabase! ingestion)
    ["load-metabase! unexpectedly succeeded"]
    (catch Exception e
      (cause-chain-messages e))))

(deftest schema-validation-opt-out-reaches-import-test
  (testing (str "GHY-4241: MB_SERIALIZATION_SKIP_SCHEMA_VALIDATION has to travel env var -> Setting -> the binding "
                "in load-metabase! -> import-mbql. Nothing else covers that chain, so dropping the binding would "
                "silently disable the opt-out.")
    (let [extracted (atom nil)]
      (mt/with-empty-h2-app-db!
        (let [db   (ts/create! :model/Database :name "my-db")
              coll (ts/create! :model/Collection :name "Some collection")
              card (ts/create! :model/Card
                               :name          "Native with a variable"
                               :collection_id (:id coll)
                               :dataset_query {:database (:id db)
                                               :type     :native
                                               :native   {:template-tags {"id" {:id           "e2d15f07-37b3-01fc-3944-2ff860a5eb46"
                                                                                :name         "id"
                                                                                :display-name "ID"
                                                                                :type         :number}}
                                                          :query         "SELECT 1 WHERE x = {{id}}"}})]
          (reset! extracted {:db   (ts/extract-one "Database" (:id db))
                             :coll (ts/extract-one "Collection" (:id coll))
                             :card (ts/extract-one "Card" (:id card))})))
      ;; a tag type this version has no representation for - what an export from a newer Metabase that introduced
      ;; one would look like
      (let [{:keys [db coll card]} @extracted
            bad-card  (assoc-in card [:dataset_query :stages 0 :template-tags]
                                {"id" {:type :tag-type-from-the-future :name "id" :display-name "ID" :id "abc-123"}})
            ingestion #(ts/ingestion-in-memory [db coll bad-card])
            ours?     #(some (partial re-find #"does not match this Metabase's query schema") %)]
        (testing "by default the validation of the query by its import transform refuses the import"
          (mt/with-empty-h2-app-db!
            (mt/with-log-messages-for-level [messages [metabase-enterprise.serialization :warn]]
              (is (ours? (load-failure-messages! (ingestion))))
              (testing "and the import logs how to skip it"
                (is (some (comp (partial re-find #"MB_SERIALIZATION_SKIP_SCHEMA_VALIDATION") :message) (messages)))))))
        (testing "with the opt-out set the schema check is skipped, so the import fails downstream instead"
          (mt/with-empty-h2-app-db!
            (mt/with-temp-env-var-value! [mb-serialization-skip-schema-validation "true"]
              (let [messages (load-failure-messages! (ingestion))]
                (is (some (partial re-find #"Invalid input.*:template-tags") messages))
                (is (not (ours? messages)))))))))))

(deftest import-checks-non-query-columns-against-schema-test
  (testing "the entity check refuses an invalid column that is no query, and the import validates the query columns itself"
    (let [extracted (atom nil)]
      (mt/with-empty-h2-app-db!
        (let [db   (ts/create! :model/Database :name "my-db")
              coll (ts/create! :model/Collection :name "Some collection")
              card (ts/create! :model/Card
                               :name          "Native"
                               :collection_id (:id coll)
                               :dataset_query {:database (:id db) :type :native :native {:query "SELECT 1"}})]
          (reset! extracted {:db   (ts/extract-one "Database" (:id db))
                             :coll (ts/extract-one "Collection" (:id coll))
                             :card (ts/extract-one "Card" (:id card))})))
      (let [{:keys [db coll card]} @extracted
            load!                  #(load-failure-messages! (ts/ingestion-in-memory [db coll %]))]
        (testing "control: the card loads"
          (mt/with-empty-h2-app-db!
            (is (serdes.load/load-metabase! (ts/ingestion-in-memory [db coll card])))))
        (testing "an invalid column that is no query is refused by the entity check"
          (mt/with-empty-h2-app-db!
            (is (some (partial re-find #"Invalid Card .*:name") (load! (assoc card :name 5))))))
        (testing "an invalid query is refused by the import of the query column, not by the entity check"
          (mt/with-empty-h2-app-db!
            (let [messages (load! (assoc-in card [:dataset_query :stages 0 :template-tags]
                                            {"id" {:type :tag-type-from-the-future :name "id" :display-name "ID" :id "abc-123"}}))]
              (is (some (partial re-find #"does not match this Metabase's query schema") messages))
              (is (not-any? (partial re-find #"Invalid Card ") messages)))))))))

(deftest http-action-dashcards-are-dropped-test
  (testing "an older export's HTTP action does not load, and only the dashboard buttons that ran it are dropped"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db        (ts/create! :model/Database :name "my-db")
                coll      (ts/create! :model/Collection :name "Actions")
                model     (ts/create! :model/Card
                                      :name          "A model"
                                      :type          :model
                                      :collection_id (:id coll)
                                      :database_id   (:id db)
                                      :dataset_query {:database (:id db)
                                                      :type     :native
                                                      :native   {:query "SELECT 1"}})
                action    (ts/create! :model/Action :name "Old HTTP" :type :query :model_id (:id model))
                _         (ts/create! :model/QueryAction
                                      :action_id     (:id action)
                                      :dataset_query {:database (:id db) :type :native :native {:query "UPDATE t SET x = 1"}})
                dashboard (ts/create! :model/Dashboard :name "Buttons" :collection_id (:id coll))]
            (ts/create! :model/DashboardCard :dashboard_id (:id dashboard) :action_id (:id action))
            (ts/create! :model/DashboardCard :dashboard_id (:id dashboard) :card_id (:id model))
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
        (ts/with-db dest-db
          (serdes.load/load-metabase! (ts/ingestion-in-memory
                                       (for [entity @serialized]
                                         (cond-> entity
                                           (= "Action" (-> entity :serdes/meta last :model))
                                           (-> (assoc :type "http") (dissoc :query))))))
          (let [dashboard-id (t2/select-one-pk :model/Dashboard :name "Buttons")]
            (is (not (t2/exists? :model/Action :name "Old HTTP")))
            (is (some? dashboard-id))
            (is (=? [{:card_id pos-int? :action_id nil}]
                    (t2/select :model/DashboardCard :dashboard_id dashboard-id)))))))))

(deftest load-basics-test
  (testing "a simple, fresh collection is imported"
    (let [serialized (atom nil)
          eid1       "0123456789abcdef_0123"]
      (ts/with-dbs [source-db dest-db]
        (testing "extraction succeeds"
          (ts/with-db source-db
            (ts/create! :model/Collection :name "Basic Collection" :entity_id eid1)
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))
            (is (some (fn [entity] (= [:model/Collection eid1] (serialization/key-of entity)))
                      @serialized))))
        (testing "loading into an empty database succeeds"
          (ts/with-db dest-db
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            ;; the trash is serialized and loaded, so restrict to nil type
            (let [colls (t2/select :model/Collection :type nil)]
              (is (= 1 (count colls)))
              (is (= "Basic Collection" (:name (first colls))))
              (is (= eid1               (:entity_id (first colls)))))))
        (testing "loading again into the same database does not duplicate"
          (ts/with-db dest-db
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (let [colls (t2/select :model/Collection :type nil)]
              (is (= 1 (count colls)))
              (is (= "Basic Collection" (:name (first colls))))
              (is (= eid1               (:entity_id (first colls)))))))))))

(deftest user-settings-round-trip-test
  (testing "Table settings, Field settings and Dimensions round-trip as entities of their own"
    (let [serialized (atom nil)
          extract    extract-where]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db    (ts/create! :model/Database :name "my-db")
                table (ts/create! :model/Table :name "customers" :db_id (:id db))
                age   (ts/create! :model/Field :name "age" :table_id (:id table))
                email (ts/create! :model/Field :name "email" :table_id (:id table))]
            (t2/insert! :model/TableUserSettings {:table_id (:id table) :display_name "Renamed"})
            (t2/insert! :model/FieldUserSettings {:field_id (:id age) :description "edited"})
            (ts/create! :model/Dimension :field_id (:id email) :name "Email" :type :internal)
            (reset! serialized
                    (-> [(ts/extract-one "Database" (:id db))
                         (ts/extract-one "Table" (:id table))
                         (ts/extract-one "Field" (:id age))
                         (ts/extract-one "Field" (:id email))]
                        (into (extract "TableUserSettings" :table_id [(:id table)]))
                        (into (extract "FieldUserSettings" :field_id [(:id age)]))
                        (into (extract "Dimension" :field_id [(:id email)]))))))
        (testing "each is extracted on its own, with nothing nested"
          (is (=? {:display_name "Renamed"} (first (by-model @serialized "TableUserSettings"))))
          (is (not (contains? (first (by-model @serialized "TableUserSettings")) :fields)))
          (is (=? [{:description "edited"}] (by-model @serialized "FieldUserSettings")))
          (is (=? [{:name "Email"}] (by-model @serialized "Dimension")))
          (is (not-any? #(contains? % :dimensions) (by-model @serialized "Field"))))
        (ts/with-db dest-db
          (let [db    (ts/create! :model/Database :name "my-db")
                table (ts/create! :model/Table :name "customers" :db_id (:id db))
                age   (ts/create! :model/Field :name "age" :table_id (:id table))
                email (ts/create! :model/Field :name "email" :table_id (:id table))]
            (ts/create! :model/Dimension :field_id (:id email) :name "Local" :type :internal)
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (is (= "Renamed" (t2/select-one-fn :display_name :model/TableUserSettings :table_id (:id table))))
            (is (= "edited" (t2/select-one-fn :description :model/FieldUserSettings :field_id (:id age))))
            (testing "the imported Dimension replaces the Field's local one"
              (is (= ["Email"] (t2/select-fn-vec :name :model/Dimension :field_id (:id email)))))))))))

(deftest user-settings-import-on-missing-database-test
  (testing "Table settings, Field settings and Dimensions alone create a stub database when theirs is missing"
    (let [serialized (atom nil)
          extract    extract-where]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db    (ts/create! :model/Database :name "source-only-db")
                table (ts/create! :model/Table :name "customers" :db_id (:id db))
                age   (ts/create! :model/Field :name "age" :table_id (:id table))
                email (ts/create! :model/Field :name "email" :table_id (:id table))]
            (t2/insert! :model/TableUserSettings {:table_id (:id table) :display_name "Renamed"})
            (t2/insert! :model/FieldUserSettings {:field_id (:id age) :description "edited"})
            (ts/create! :model/Dimension :field_id (:id email) :name "Email" :type :internal)
            (reset! serialized
                    (-> []
                        (into (extract "TableUserSettings" :table_id [(:id table)]))
                        (into (extract "FieldUserSettings" :field_id [(:id age)]))
                        (into (extract "Dimension" :field_id [(:id email)]))))))
        (ts/with-db dest-db
          (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
          (let [stub  (t2/select-one :model/Database :name "source-only-db")
                table (t2/select-one :model/Table :db_id (:id stub) :name "customers")]
            (is (true? (:is_stub stub)))
            (is (= "Renamed" (t2/select-one-fn :display_name :model/TableUserSettings :table_id (:id table))))
            (is (= "edited" (t2/select-one-fn :description :model/FieldUserSettings
                                              :field_id (t2/select-one-pk :model/Field :table_id (:id table) :name "age"))))
            (is (= ["Email"] (t2/select-fn-vec :name :model/Dimension
                                               :field_id (t2/select-one-pk :model/Field :table_id (:id table) :name "email"))))))))))

(deftest field-user-settings-survive-connecting-a-stub-database-test
  (testing "Field settings imported onto a stub database survive connecting it and syncing, and export again"
    (let [db-name    (mt/random-name)
          extract    #(extract-where "FieldUserSettings" :field_id %)
          serialized (mt/with-temp [:model/Database {db-id :id}    {:name db-name}
                                    :model/Table    {table-id :id} {:db_id db-id :schema "PUBLIC" :name "VENUES"}
                                    :model/Field    {price-id :id} {:table_id table-id :name "PRICE"}
                                    :model/Field    {name-id :id}  {:table_id table-id :name "NAME"}]
                       (t2/insert! :model/FieldUserSettings {:field_id       price-id
                                                             :semantic_type  :type/Currency
                                                             :effective_type :type/Integer
                                                             :description    "In dollars"})
                       (t2/insert! :model/FieldUserSettings {:field_id name-id :semantic_type :type/City})
                       (extract [price-id name-id]))]
      (try
        (serdes.load/load-metabase! (ts/ingestion-in-memory serialized))
        (let [stub      (t2/select-one :model/Database :name db-name)
              table-id  (t2/select-one-pk :model/Table :db_id (:id stub) :schema "PUBLIC" :name "VENUES")
              field-ids (t2/select-pks-vec :model/Field :table_id table-id {:order-by [[:name :asc]]})
              settings  #(t2/select-fn->fn :field_id (juxt :semantic_type :semantic_type_set :effective_type)
                                           :model/FieldUserSettings :field_id [:in field-ids])]
          (is (true? (:is_stub stub)))
          (is (= {:type/Currency true :type/City true}
                 (into {} (map (juxt first second)) (vals (settings)))))
          (t2/update! :model/Database :id (:id stub) {:engine :h2 :details (:details (mt/db)) :is_stub false})
          (sync/sync-db-metadata! (:id (t2/select-one :model/Database :id (:id stub))))
          (testing "sync reactivates the stub Fields and gives them their real base types"
            (is (=? [{:name "NAME" :active true :base_type :type/Text}
                     {:name "PRICE" :active true :base_type :type/Integer}]
                    (t2/select [:model/Field :name :active :base_type] :id [:in field-ids] {:order-by [[:name :asc]]}))))
          (testing "the imported user settings are kept"
            (is (= #{[:type/Currency true :type/Integer] [:type/City true nil]}
                   (set (vals (settings))))))
          (testing "and a later export still carries them"
            (is (=? [{:semantic_type :type/City :semantic_type_set true}
                     {:semantic_type :type/Currency :semantic_type_set true :description "In dollars"}]
                    (sort-by (comp str :semantic_type) (extract field-ids))))))
        (finally
          (t2/delete! :model/Database :name db-name))))))

(deftest stub-database-survives-a-rolled-back-referrer-test
  (testing "A stub created inside a failed entity's transaction is not reused from the cache by the next entity"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db    (ts/create! :model/Database :name "source-only-db")
                table (ts/create! :model/Table :name "customers" :db_id (:id db))
                coll  (ts/create! :model/Collection :name "coll")
                mp    (lib-be/application-database-metadata-provider (:id db))
                query (lib/query mp (lib.metadata/table mp (:id table)))
                bad   (ts/create! :model/Card :name "bad" :collection_id (:id coll) :database_id (:id db)
                                  :table_id (:id table) :dataset_query query)
                good  (ts/create! :model/Card :name "good" :collection_id (:id coll) :database_id (:id db)
                                  :table_id (:id table) :dataset_query query)]
            (reset! serialized [(ts/extract-one "Collection" (:id coll))
                                (ts/extract-one "Card" (:id bad))
                                (ts/extract-one "Card" (:id good))])))
        (ts/with-db dest-db
          (serdes.load/load-metabase! (ts/ingestion-in-memory (update @serialized 1 assoc :name nil))
                                      :continue-on-error true)
          (let [stub (t2/select-one :model/Database :name "source-only-db")]
            (is (true? (:is_stub stub)))
            (is (not (t2/exists? :model/Card :name "bad")))
            (is (=? {:database_id (:id stub)}
                    (t2/select-one :model/Card :name "good")))))))))

(deftest table-owner-import-test
  (testing "a Table's owner is imported by email, and an older file's local id is kept"
    (mt/with-empty-h2-app-db!
      (let [db    (ts/create! :model/Database :name "my-db")
            owner (ts/create! :model/User :first_name "Table" :last_name "Owner" :email "owner@example.com")
            other (ts/create! :model/User :first_name "Other" :last_name "User" :email "other@example.com")
            table (ts/create! :model/Table :name "customers" :db_id (:id db) :owner_user_id (:id owner))
            file  (ts/extract-one "Table" (:id table))
            load! (fn [entity] (serdes.load/load-metabase! (ts/ingestion-in-memory [entity])))]
        (t2/update! :model/Table :id (:id table) {:owner_user_id nil})
        (load! file)
        (is (= (:id owner) (t2/select-one-fn :owner_user_id :model/Table :id (:id table))))
        (load! (assoc file :owner_user_id (:id other)))
        (is (= (:id other) (t2/select-one-fn :owner_user_id :model/Table :id (:id table))))))))

(deftest field-user-settings-import-clears-unset-values-test
  (testing "importing a Field's settings over an existing row clears the user values its file leaves out"
    (mt/with-empty-h2-app-db!
      (let [db       (ts/create! :model/Database :name "my-db")
            table    (ts/create! :model/Table :name "customers" :db_id (:id db))
            email    (ts/create! :model/Field :name "email" :table_id (:id table))
            id       (t2/insert-returning-pk! :model/FieldUserSettings {:field_id (:id email) :description "edited"})
            settings (ts/extract-one "FieldUserSettings" id)]
        (t2/update! :model/FieldUserSettings :field_id (:id email) {:display_name "Local"})
        (serdes.load/load-metabase! (ts/ingestion-in-memory [settings]))
        (is (=? {:description "edited" :display_name nil}
                (t2/select-one :model/FieldUserSettings :field_id (:id email))))))))

(deftest osi-ai-context-import-updates-one-row-test
  (testing "importing an OsiAiContext over an existing row leaves the other rows of its entity type as they are"
    (mt/with-empty-h2-app-db!
      (let [db       (ts/create! :model/Database :name "my-db")
            orders   (ts/create! :model/Table :name "orders" :db_id (:id db))
            people   (ts/create! :model/Table :name "people" :db_id (:id db))
            context  (fn [table] (t2/select-one-fn :ai_context :model/OsiAiContext
                                                   :entity_type "table" :entity_local_id (:id table)))]
        (t2/insert! :model/OsiAiContext [{:entity_type "table" :entity_local_id (:id orders) :ai_context {:instructions "Orders"}}
                                         {:entity_type "table" :entity_local_id (:id people) :ai_context {:instructions "People"}}])
        (let [exported (ts/extract-one "OsiAiContext" [:= :entity_local_id (:id orders)])]
          (serdes.load/load-metabase! (ts/ingestion-in-memory [(assoc-in exported [:ai_context :instructions] "Sales")])))
        (is (= {:instructions "Sales"} (context orders)))
        (is (= {:instructions "People"} (context people)))))))

(deftest nested-field-dimension-import-test
  (testing "a Dimension of a nested Field in a Table without a schema imports onto that Field"
    (mt/with-empty-h2-app-db!
      (let [db        (ts/create! :model/Database :name "my-db")
            table     (ts/create! :model/Table :name "orders" :db_id (:id db))
            customer  (ts/create! :model/Field :name "customer" :table_id (:id table))
            tier      (ts/create! :model/Field :name "tier" :table_id (:id table) :parent_id (:id customer))
            dimension (ts/create! :model/Dimension :field_id (:id tier) :name "Tier" :type :internal)
            extracted (ts/extract-one "Dimension" (:entity_id dimension))
            tables    (t2/count :model/Table)]
        (t2/delete! :model/Dimension :field_id (:id tier))
        (serdes.load/load-metabase! (ts/ingestion-in-memory [extracted]))
        (is (= [(:id tier)] (t2/select-fn-vec :field_id :model/Dimension :entity_id (:entity_id dimension))))
        (is (= tables (t2/count :model/Table)))))))

(defn- path-meta
  "The full `:serdes/meta` path an export up to release 64 wrote, from `[model id]` pairs."
  [& pairs]
  (mapv (fn [[model id]] {:model model :id id}) pairs))

(deftest legacy-path-identity-import-test
  (testing "files that keep their identity only in their full `serdes/meta` path, as releases up to 64 wrote them, import"
    (mt/with-empty-h2-app-db!
      (let [db             (ts/create! :model/Database :name "my-db")
            customers      (ts/create! :model/Table :name "customers" :schema "PUBLIC" :db_id (:id db))
            orders         (ts/create! :model/Table :name "orders" :schema nil :db_id (:id db))
            age            (ts/create! :model/Field :name "age" :table_id (:id customers))
            email          (ts/create! :model/Field :name "email" :table_id (:id customers))
            address        (ts/create! :model/Field :name "address" :table_id (:id customers))
            city           (ts/create! :model/Field :name "city" :table_id (:id customers) :parent_id (:id address))
            total          (ts/create! :model/Field :name "total" :table_id (:id orders))
            quantity       (ts/create! :model/Field :name "quantity" :table_id (:id orders))
            customers-path [["Database" "my-db"] ["Schema" "PUBLIC"] ["Table" "customers"]]
            orders-path    [["Database" "my-db"] ["Table" "orders"]]
            files          {"databases/my_db/schemas/PUBLIC/tables/customers/customers___tableusersettings.yaml"
                            {:display_name "Clients"
                             :serdes/meta  (apply path-meta (conj customers-path ["TableUserSettings" "1"]))
                             :fields       [{:description "years"
                                             :serdes/meta (apply path-meta (conj customers-path ["Field" "age"]
                                                                                 ["FieldUserSettings" "1"]))}]}
                            "databases/my_db/schemas/PUBLIC/tables/customers/fields/email___fieldvalues.yaml"
                            {:type        "full"
                             :values      ["a@b.example"]
                             :serdes/meta (apply path-meta (conj customers-path ["Field" "email"] ["FieldValues" "0"]))}
                            "databases/my_db/schemas/PUBLIC/tables/customers/fields/city___dimension.yaml"
                            {:entity_id   "cityDimensionAAAAAAAA"
                             :name        "City"
                             :type        "internal"
                             :serdes/meta (apply path-meta (conj customers-path ["Field" "address"] ["Field" "city"]
                                                                 ["Dimension" "cityDimensionAAAAAAAA"]))}
                            "databases/my_db/tables/orders/fields/total___fieldusersettings.yaml"
                            {:description "Order total"
                             :serdes/meta (apply path-meta (conj orders-path ["Field" "total"] ["FieldUserSettings" "1"]))}
                            "databases/my_db/tables/orders/fields/quantity___fieldusersettings.yaml"
                            {:description "Items"
                             :serdes/meta (apply path-meta (conj orders-path ["Field" "quantity"] ["FieldUserSettings" "1"]))}
                            "osi_ai_context/my_db_orders.yaml"
                            {:ai_context  {:instructions "Use it directly." :synonyms ["sales"]}
                             :serdes/meta (apply path-meta (conj orders-path ["OsiAiContext" "ai_context"]))}}]
        (t2/insert! :model/FieldUserSettings {:field_id (:id email) :description "stale"})
        (ts/with-random-dump-dir [dump-dir "serdesv2-"]
          (doseq [[path entity] files]
            (io/make-parents dump-dir path)
            (spit (io/file dump-dir path) (yaml/generate-string entity)))
          (serdes.load/load-metabase! (serdes.ingest/ingest-yaml dump-dir)))
        (is (= "Clients" (t2/select-one-fn :display_name :model/TableUserSettings :table_id (:id customers))))
        (is (= "years" (t2/select-one-fn :description :model/FieldUserSettings :field_id (:id age))))
        (is (not (t2/exists? :model/FieldUserSettings :field_id (:id email))))
        (is (= ["a@b.example"] (t2/select-one-fn :values :model/FieldValues :field_id (:id email) :type :full)))
        (is (= "City" (t2/select-one-fn :name :model/Dimension :field_id (:id city))))
        (is (= "Order total" (t2/select-one-fn :description :model/FieldUserSettings :field_id (:id total))))
        (is (= "Items" (t2/select-one-fn :description :model/FieldUserSettings :field_id (:id quantity))))
        (is (=? {:instructions "Use it directly."}
                (t2/select-one-fn :ai_context :model/OsiAiContext :entity_type "table" :entity_local_id (:id orders))))))))

(deftest settings-continue-on-error-test
  (testing "setting that cannot be set is skipped with continue-on-error, and the other settings are set"
    (mt/with-temporary-setting-values [site-name "Before"]
      (let [settings [{:serdes/meta [{:model "Setting"}] :key "no-such-setting-from-a-newer-version" :value "x"}
                      {:serdes/meta [{:model "Setting"}] :key "site-name" :value "After"}]]
        (is (thrown? Exception (serdes.load/load-metabase! (ts/ingestion-in-memory settings))))
        (let [{:keys [errors]} (serdes.load/load-metabase! (ts/ingestion-in-memory settings) :continue-on-error true)]
          (is (= 1 (count errors)))
          (is (= "After" (setting/get :site-name))))))))

(defn- exported-setting
  "The exported Setting entity of `setting-key`."
  [setting-key]
  (some #(when (= (name setting-key) (:key %)) %)
        (into [] (serialization/export :model/Setting (setting/exportable-settings)))))

(defn- setting-entity
  "A Setting entity that sets `setting-key` to `value`."
  [setting-key value]
  {:serdes/meta [{:model "Setting"}] :key (name setting-key) :value value})

(deftest typed-setting-round-trip-test
  (testing "typed setting exported to YAML is imported as its typed value through its setter"
    (let [formatting {:type/Number {:number_separators ".,"}}]
      (mt/with-temporary-raw-setting-values [custom-formatting nil]
        (setting/set! :custom-formatting formatting)
        (ts/with-random-dump-dir [dump-dir "serdesv2-"]
          (serdes.storage/store! [(exported-setting :custom-formatting)] (serdes.storage.files/file-writer dump-dir))
          (setting/set! :custom-formatting {})
          (serdes.load/load-metabase! (serdes.ingest/ingest-yaml dump-dir))
          (is (= formatting (setting/get :custom-formatting))))
        (testing "value its setter refuses is not set"
          (let [{:keys [errors]} (serdes.load/load-metabase!
                                  (ts/ingestion-in-memory
                                   [(setting-entity :custom-formatting
                                                    (json/encode {:type/Number {:number_separators "x"}}))])
                                  :continue-on-error true)]
            (is (= 1 (count errors)))
            (is (= formatting (setting/get :custom-formatting)))))))))

(deftest feature-gated-setting-import-test
  (testing "setting whose premium feature is missing is not set"
    (mt/with-temporary-raw-setting-values [application-name nil]
      (mt/with-premium-features #{}
        (let [ingestion (ts/ingestion-in-memory [(setting-entity :application-name "Acme")])]
          (is (thrown-with-msg? Exception #"feature :whitelabel is not available"
                                (serdes.load/load-metabase! ingestion)))
          (is (= 1 (count (:errors (serdes.load/load-metabase! ingestion :continue-on-error true)))))
          (is (nil? (setting/db-stored-value :application-name)))))
      (testing "unless it would leave the stored value as it is"
        (mt/with-premium-features #{}
          (is (empty? (:errors (serdes.load/load-metabase!
                                (ts/ingestion-in-memory [(setting-entity :application-name nil)])))))))
      (testing "with the feature it is set"
        (mt/with-premium-features #{:whitelabel}
          (serdes.load/load-metabase! (ts/ingestion-in-memory [(setting-entity :application-name "Acme")]))
          (is (= "Acme" (setting/db-stored-value :application-name))))))))

(deftest env-var-setting-import-test
  (testing "setting an environment variable sets is not overwritten"
    (mt/with-temporary-raw-setting-values [site-name "Stored"]
      (mt/with-temp-env-var-value! [mb-site-name "From an env var"]
        (let [ingestion (ts/ingestion-in-memory [(setting-entity :site-name "Imported")])]
          (is (thrown-with-msg? Exception #"set by the environment variable MB_SITE_NAME"
                                (serdes.load/load-metabase! ingestion)))
          (is (= 1 (count (:errors (serdes.load/load-metabase! ingestion :continue-on-error true)))))
          (is (= "Stored" (setting/db-stored-value :site-name))))))))

(deftest escape-continue-on-error-roundtrip-test
  (testing "archive exported past escape analysis imports under continue-on-error without crashing (#74622)"
    (let [serialized  (atom nil)
          coll-eid    (atom nil)
          clean-eid   (atom nil)
          dash-eid    (atom nil)
          escaped-eid (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db      (ts/create! :model/Database :name "rt-db")
                table   (ts/create! :model/Table :name "t" :db_id (:id db))
                user    (ts/create! :model/User :first_name "A" :last_name "B" :email "a@b.example")
                target  (ts/create! :model/Collection :name "Target")
                outside (ts/create! :model/Collection :name "Outside (not exported)")
                q       {:type :query :database (:id db) :query {:source-table (:id table)}}
                clean   (ts/create! :model/Card :name "Clean" :collection_id (:id target)
                                    :database_id (:id db) :table_id (:id table)
                                    :query_type :query :dataset_query q :creator_id (:id user))
                ;; lives outside the target collection, so it "escapes"
                escaped (ts/create! :model/Card :name "Escaped" :collection_id (:id outside)
                                    :database_id (:id db) :table_id (:id table)
                                    :query_type :query :dataset_query q :creator_id (:id user))
                dash    (ts/create! :model/Dashboard :name "Dash" :collection_id (:id target) :creator_id (:id user))]
            (ts/create! :model/DashboardCard :dashboard_id (:id dash) :card_id (:id clean))
            (ts/create! :model/DashboardCard :dashboard_id (:id dash) :card_id (:id escaped))
            (reset! coll-eid (:entity_id target))
            (reset! clean-eid (:entity_id clean))
            (reset! dash-eid (:entity_id dash))
            (reset! escaped-eid (:entity_id escaped))
            (reset! serialized
                    (into [] (serdes.extract/extract {:include-h2? true :targets           [[:model/Collection (:id target)]]
                                                      :no-settings       true
                                                      :continue-on-error true})))))
        (testing "export keeps the collection, clean card and dashboard, leaves the escaped card out"
          (is (contains? (ids-by-model @serialized "Collection") @coll-eid))
          (is (contains? (ids-by-model @serialized "Card") @clean-eid))
          (is (not (contains? (ids-by-model @serialized "Card") @escaped-eid)))
          (is (contains? (ids-by-model @serialized "Dashboard") @dash-eid)))
        ;; The dashboard carries a dashcard pointing at the escaped card, which isn't in the archive. Under
        ;; continue-on-error the import skips that dashboard (load-metabase! wraps each entity in try/catch)
        ;; rather than aborting, and everything else lands. We do NOT promise a strict (default) import works.
        (testing "import under continue-on-error doesn't crash; the dangling dashboard is skipped, the rest lands"
          (ts/with-db dest-db
            (let [report (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized) {:continue-on-error true})]
              (is (some? (t2/select-one :model/Collection :entity_id @coll-eid)) "target collection imported")
              (is (some? (t2/select-one :model/Card :entity_id @clean-eid)) "clean card imported")
              (is (nil? (t2/select-one :model/Card :entity_id @escaped-eid)) "escaped card not imported")
              (is (nil? (t2/select-one :model/Dashboard :entity_id @dash-eid))
                  "the dashboard that needs the escaped card is skipped, not imported with a dangling ref")
              (is (seq (:errors report)) "the skipped dashboard is recorded as an import error"))))))))

(deftest deserialization-nested-collections-test
  (testing "with a three-level nesting of collections"
    (let [serialized (atom nil)
          parent     (atom nil)
          child      (atom nil)
          grandchild (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (testing "serialization of the three collections"
          (ts/with-db source-db
            (reset! parent     (ts/create! :model/Collection :name "Parent Collection" :location "/"))
            (reset! child      (ts/create! :model/Collection
                                           :name "Child Collection"
                                           :location (format "/%d/" (:id @parent))))
            (reset! grandchild (ts/create! :model/Collection
                                           :name "Grandchild Collection"
                                           :location (format "/%d/%d/" (:id @parent) (:id @child))))
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
        (testing "deserialization into a database that already has the parent, but with a different ID"
          (ts/with-db dest-db
            (ts/create! :model/Collection :name "Unrelated Collection")
            (ts/create! :model/Collection :name "Parent Collection" :location "/" :entity_id (:entity_id @parent))
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (let [parent-dest     (t2/select-one :model/Collection :entity_id (:entity_id @parent))
                  child-dest      (t2/select-one :model/Collection :entity_id (:entity_id @child))
                  grandchild-dest (t2/select-one :model/Collection :entity_id (:entity_id @grandchild))]
              (is (some? parent-dest))
              (is (some? child-dest))
              (is (some? grandchild-dest))
              (is (not= (:id parent-dest) (:id @parent)) "should have different primary keys")
              (is (= 4 (t2/count :model/Collection :type nil)))
              (is (= "/"
                     (:location parent-dest)))
              (is (= (format "/%d/" (:id parent-dest))
                     (:location child-dest)))
              (is (= (format "/%d/%d/" (:id parent-dest) (:id child-dest))
                     (:location grandchild-dest))))))))))

(deftest deserialization-database-table-field-test
  (testing "databases, tables and fields are nested in namespaces"
    (let [serialized (atom nil)
          db1s       (atom nil)
          db1d       (atom nil)
          db2s       (atom nil)
          db2d       (atom nil)
          t1s        (atom nil)
          t2s        (atom nil)
          f1s        (atom nil)
          f2s        (atom nil)
          f3s        (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (testing "serializing the two databases"
          (ts/with-db source-db
            (reset! db1s (ts/create! :model/Database :name "db1"))
            (reset! t1s  (ts/create! :model/Table    :name "posts" :db_id (:id @db1s)))
            (reset! db2s (ts/create! :model/Database :name "db2"))
            (reset! t2s  (ts/create! :model/Table    :name "posts" :db_id (:id @db2s))) ; Deliberately the same name!
            (reset! f1s  (ts/create! :model/Field    :name "Target Field" :table_id (:id @t1s)))
            (reset! f2s  (ts/create! :model/Field    :name "Foreign Key"
                                     :table_id (:id (ts/create! :model/Table :name "comments" :db_id (:id @db1s)))
                                     :fk_target_field_id (:id @f1s)))
            (reset! f3s  (ts/create! :model/Field    :name "Nested Field"   :table_id (:id @t1s) :parent_id (:id @f1s)))
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
        (testing "serialization of databases is based on the :name"
          (is (= #{(:name @db1s) (:name @db2s) "test-data (h2)"} ; TODO I'm not sure where the `test-data` one comes from.
                 (ids-by-model @serialized "Database"))))
        (testing "tables reference their databases by name"
          (is (= #{(:name @db1s) (:name @db2s) "test-data (h2)"}
                 (->> @serialized
                      (filter #(-> % :serdes/meta last :model (= "Table")))
                      (map :db_id)
                      set))))
        (testing "foreign key references are serialized as a field path"
          (is (= ["db1" nil "posts" "Target Field"]
                 (->> @serialized
                      (u/seek #(and (-> % :serdes/meta last :model (= "Field"))
                                    (-> % :name (= "Foreign Key"))))
                      :fk_target_field_id))))
        (testing "Parent field references are serialized as a field path"
          (is (= ["db1" nil "posts" "Target Field"]
                 (->> @serialized
                      (u/seek #(and (-> % :serdes/meta last :model (= "Field"))
                                    (-> % :name (= "Nested Field"))))
                      :parent_id))))
        (testing "deserialization works properly, keeping the same-named tables apart"
          (ts/with-db dest-db
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (reset! db1d (t2/select-one :model/Database :name (:name @db1s)))
            (reset! db2d (t2/select-one :model/Database :name (:name @db2s)))
            (is (= 3 (t2/count :model/Database)))
            (is (every? #(= "complete" (:initial_sync_status %)) (t2/select :model/Database)))
            (is (= #{"db1" "db2" "test-data (h2)"}
                   (t2/select-fn-set :name :model/Database)))
            (is (= #{(:id @db1d) (:id @db2d)}
                   (t2/select-fn-set :db_id :model/Table :name "posts")))
            (is (t2/exists? :model/Table :name "posts" :db_id (:id @db1d)))
            (is (t2/exists? :model/Table :name "posts" :db_id (:id @db2d)))
            (is (= (t2/select-one-fn :id :model/Field :name (:name @f1s))
                   (t2/select-one-fn :fk_target_field_id :model/Field :name (:name @f2s))))
            (is (= (t2/select-one-fn :id :model/Field :name (:name @f1s))
                   (t2/select-one-fn :parent_id :model/Field :name (:name @f3s))))))))))

(deftest card-dataset-query-test
  ;; Card.dataset_query is a JSON-encoded MBQL query, which contain database, table, and field IDs - these need to be
  ;; converted to a portable form and read back in.
  ;; This test has a database, table and fields, that exist on both sides with different IDs, and expects a card that
  ;; references those fields to be correctly loaded with the dest IDs.
  (testing "embedded MBQL in Card :dataset-query is portable"
    (let [serialized (atom nil)
          coll1s     (atom nil)
          db1s       (atom nil)
          table1s    (atom nil)
          field1s    (atom nil)
          card1s     (atom nil)
          user1s     (atom nil)
          db1d       (atom nil)
          table1d    (atom nil)
          field1d    (atom nil)
          user1d     (atom nil)
          card1d     (atom nil)
          db2d       (atom nil)
          table2d    (atom nil)
          field2d    (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (testing "serializing the original database, table, field and card"
          (ts/with-db source-db
            (reset! coll1s  (ts/create! :model/Collection :name "pop! minis"))
            (reset! db1s    (ts/create! :model/Database :name "my-db"))
            (reset! table1s (ts/create! :model/Table :name "customers" :db_id (:id @db1s)))
            (reset! field1s (ts/create! :model/Field :name "age"    :table_id (:id @table1s)))
            (reset! user1s  (ts/create! :model/User  :first_name "Tom" :last_name "Scholz" :email "tom@bost.on"))
            (reset! card1s  (ts/create! :model/Card
                                        :database_id   (:id @db1s)
                                        :table_id      (:id @table1s)
                                        :collection_id (:id @coll1s)
                                        :creator_id    (:id @user1s)
                                        :query_type    :query
                                        :name          "Example Card"
                                        :dataset_query {:type     :query
                                                        :query    {:source-table (:id @table1s)
                                                                   :filter       [:>= [:field (:id @field1s) nil] 18]
                                                                   :aggregation  [[:count]]}
                                                        :database (:id @db1s)}
                                        :display        :line))
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
        (testing "the serialized form is as desired"
          (let [card (first (by-model @serialized "Card"))]
            (is (=? {:lib/type :mbql/query
                     :stages   [{:source-table ["my-db" nil "customers"]
                                 :filters      [[:>= {} [:field {} ["my-db" nil "customers" "age"]] 18]]
                                 :aggregation  [[:count {}]]}]
                     :database "my-db"}
                    (:dataset_query card)))))
        (testing "deserializing adjusts the IDs properly"
          (ts/with-db dest-db
            ;; A different database and tables, so the IDs don't match.
            (reset! db2d    (ts/create! :model/Database :name "other-db"))
            (reset! table2d (ts/create! :model/Table    :name "orders" :db_id (:id @db2d)))
            (reset! field2d (ts/create! :model/Field    :name "subtotal" :table_id (:id @table2d)))
            (reset! user1d  (ts/create! :model/User  :first_name "Tom" :last_name "Scholz" :email "tom@bost.on"))
            ;; Load the serialized content.
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            ;; Fetch the relevant bits
            (reset! db1d    (t2/select-one :model/Database :name "my-db"))
            (reset! table1d (t2/select-one :model/Table :name "customers"))
            (reset! field1d (t2/select-one :model/Field :table_id (:id @table1d) :name "age"))
            (reset! card1d  (t2/select-one :model/Card  :name "Example Card"))
            (testing "the main Database, Table, and Field have different IDs now"
              (is (not= (:id @db1s) (:id @db1d)))
              (is (not= (:id @table1s) (:id @table1d)))
              (is (not= (:id @field1s) (:id @field1d))))
            (is (not= (:dataset_query @card1s)
                      (:dataset_query @card1d)))
            (testing "the Card's query is based on the new Database, Table, and Field IDs"
              (is (=? {:lib/type :mbql/query
                       :stages   [{:source-table (:id @table1d)
                                   :filters      [[:>= {}
                                                   [:field {} (:id @field1d)]
                                                   18]]
                                   :aggregation  [[:count {}]]}]
                       :database (:id @db1d)}
                      (:dataset_query @card1d))))))))))

(deftest model-result-metadata-id-roundtrips-test
  (testing "GHY-3946: deserializing a model re-derives its result_metadata :id from the query when the underlying Fields are already present, so a filter mapped to the model column keeps its value dropdown; overrides are preserved"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (testing "serialize a model whose CATEGORY column carries a user override"
          (ts/with-db source-db
            (let [coll  (ts/create! :model/Collection :name "models")
                  db    (ts/create! :model/Database :name "my-db")
                  table (ts/create! :model/Table :name "products" :db_id (:id db))
                  field (ts/create! :model/Field :name "category" :table_id (:id table)
                                    :base_type :type/Text :semantic_type :type/Category
                                    :has_field_values :list)]
              (ts/create! :model/Card
                          :type            :model
                          :name            "Products Model"
                          :collection_id   (:id coll)
                          :database_id     (:id db)
                          :table_id        (:id table)
                          :query_type      :query
                          :dataset_query   {:type     :query
                                            :query    {:source-table (:id table)}
                                            :database (:id db)}
                          :result_metadata [{:name "category" :display_name "Custom Category"
                                             :base_type :type/Text :semantic_type :type/Category
                                             :id (:id field) :field_ref [:field (:id field) nil]
                                             :table_id (:id table)}])
              (reset! serialized (into [] (serdes.extract/extract {:include-h2? true}))))))
        (testing "the serialized model column keeps its user override"
          (let [card (first (filter #(= "Products Model" (:name %)) (by-model @serialized "Card")))
                cat  (first (filter #(= "category" (:name %)) (:result_metadata card)))]
            (is (some? cat))
            (is (= "Custom Category" (:display_name cat)))))
        (testing "loading re-derives the local :id when the data model already exists on the destination"
          (ts/with-db dest-db
            ;; the data model is already present on the destination (and at different IDs than the source)
            (ts/create! :model/Database :name "decoy")
            (let [db    (ts/create! :model/Database :name "my-db")
                  table (ts/create! :model/Table :name "products" :db_id (:id db))
                  field (ts/create! :model/Field :name "category" :table_id (:id table)
                                    :base_type :type/Text :semantic_type :type/Category
                                    :has_field_values :list)]
              (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
              (let [dest-card (t2/select-one :model/Card :name "Products Model")
                    cat       (first (filter #(= "category" (:name %)) (:result_metadata dest-card)))]
                (is (number? (:id cat))
                    "model column kept a numeric :id link after the round-trip")
                (is (= (:id field) (:id cat))
                    "model column :id points at the dest Field id")
                (is (= "Custom Category" (:display_name cat))
                    "user override on the column survived the round-trip")))))))))

(deftest card-with-unexported-table-and-field-test
  (testing "a Card referencing a Table/Field absent from the bundle still loads by synthesizing inactive rows"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (testing "serializing a database, table, field and a card that references them"
          (ts/with-db source-db
            (let [coll  (ts/create! :model/Collection :name "pop! minis")
                  db    (ts/create! :model/Database :name "my-db")
                  table (ts/create! :model/Table :name "customers" :db_id (:id db))
                  field (ts/create! :model/Field :name "age" :table_id (:id table) :base_type :type/Integer)
                  _user (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
                  mp    (lib-be/application-database-metadata-provider (:id db))
                  query (-> (lib/query mp (lib.metadata/table mp (:id table)))
                            (lib/filter (lib/>= (lib.metadata/field mp (:id field)) 18))
                            (lib/aggregate (lib/count)))]
              (ts/create! :model/Card
                          :database_id   (:id db)
                          :table_id      (:id table)
                          :collection_id (:id coll)
                          :query_type    :query
                          :name          "Example Card"
                          :dataset_query query
                          :display       :line)
              (reset! serialized (into [] (remove #(#{"Table" "Field"} (-> % :serdes/meta last :model))
                                                  (serdes.extract/extract {:include-h2? true})))))))
        (testing "the bundle has the Card but no Table/Field"
          (is (seq (by-model @serialized "Card")))
          (is (empty? (by-model @serialized "Table")))
          (is (empty? (by-model @serialized "Field"))))
        (testing "deserializing synthesizes inactive Table and Field for the dangling references"
          (ts/with-db dest-db
            (ts/create! :model/Database :name "my-db")
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (let [db    (t2/select-one :model/Database :name "my-db")
                  table (t2/select-one :model/Table :name "customers" :db_id (:id db))
                  field (and table (t2/select-one :model/Field :name "age" :table_id (:id table)))
                  card  (t2/select-one :model/Card :name "Example Card")
                  query (:dataset_query card)]
              (is (=? {:active false} table))
              (is (=? {:active false} field))
              (is (= (:id db) (lib/database-id query)))
              (is (= (:id table) (lib/primary-source-table-id query))))))))))

(deftest segment-test
  ;; Segment.definition is a JSON-encoded MBQL query, which contain database, table, and field IDs - these need to be
  ;; converted to a portable form and read back in.
  ;; This test has a database, table and fields, that exist on both sides with different IDs, and expects a segment that
  ;; references those fields to be correctly loaded with the dest IDs.
  (testing "embedded MBQL in Segment :definition is portable"
    (let [serialized (atom nil)
          coll1s     (atom nil)
          db1s       (atom nil)
          table1s    (atom nil)
          field1s    (atom nil)
          seg1s      (atom nil)
          user1s     (atom nil)
          db1d       (atom nil)
          table1d    (atom nil)
          field1d    (atom nil)
          user1d     (atom nil)
          seg1d      (atom nil)
          db2d       (atom nil)
          table2d    (atom nil)
          field2d    (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (testing "serializing the original database, table, field and card"
          (ts/with-db source-db
            (reset! coll1s  (ts/create! :model/Collection :name "pop! minis"))
            (reset! db1s    (ts/create! :model/Database :name "my-db"))
            (reset! table1s (ts/create! :model/Table :name "customers" :db_id (:id @db1s)))
            (reset! field1s (ts/create! :model/Field :name "age"    :table_id (:id @table1s)))
            (reset! user1s  (ts/create! :model/User  :first_name "Tom" :last_name "Scholz" :email "tom@bost.on"))
            (reset! seg1s   (ts/create! :model/Segment :name "Minors"
                                        :definition (let [mp (lib-be/application-database-metadata-provider (:id @db1s))]
                                                      (-> (lib/query mp (lib.metadata/table mp (:id @table1s)))
                                                          (lib/filter (lib/< (lib.metadata/field mp (:id @field1s)) 18))))
                                        :creator_id (:id @user1s)))
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
        (testing "exported form is properly converted"
          (is (=? {:database "my-db"
                   :stages   [{:filters      [[:< {} [:field {} ["my-db" nil "customers" "age"]] 18]]
                               :source-table ["my-db" nil "customers"]}]
                   :lib/type :mbql/query}
                  (-> @serialized
                      (by-model "Segment")
                      first
                      :definition))))
        (testing "deserializing adjusts the IDs properly"
          (ts/with-db dest-db
            ;; A different database and tables, so the IDs don't match.
            (reset! db2d    (ts/create! :model/Database :name "other-db"))
            (reset! table2d (ts/create! :model/Table    :name "orders" :db_id (:id @db2d)))
            (reset! field2d (ts/create! :model/Field    :name "subtotal" :table_id (:id @table2d)))
            (reset! user1d  (ts/create! :model/User  :first_name "Tom" :last_name "Scholz" :email "tom@bost.on"))
            ;; Load the serialized content.
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            ;; Fetch the relevant bits
            (reset! db1d    (t2/select-one :model/Database :name "my-db"))
            (reset! table1d (t2/select-one :model/Table :name "customers"))
            (reset! field1d (t2/select-one :model/Field :table_id (:id @table1d) :name "age"))
            (reset! seg1d   (t2/select-one :model/Segment :name "Minors"))
            (testing "the main Database, Table, and Field have different IDs now"
              (is (not= (:id @db1s) (:id @db1d)))
              (is (not= (:id @table1s) (:id @table1d)))
              (is (not= (:id @field1s) (:id @field1d))))
            (is (not= (:definition @seg1s)
                      (:definition @seg1d)))
            (testing "the Segment's definition is based on the new Database, Table, and Field IDs"
              (is (=? {:lib/type :mbql/query
                       :stages   [{:source-table (:id @table1d)
                                   :filters      [[:< {} [:field {} (:id @field1d)] 18]]}]
                       :database (:id @db1d)}
                      (:definition @seg1d))))))))))

(defn- mbql5-query
  "Create a simple MBQL 5 query for the given database and table."
  [db-id table-id]
  (let [metadata-provider (lib-be/application-database-metadata-provider db-id)
        table (lib.metadata/table metadata-provider table-id)]
    (lib/query metadata-provider table)))

(defn- mbql5-segment-definition
  "Create a simple MBQL 5 segment definition with a filter."
  [db-id table-id field-id]
  (let [metadata-provider (lib-be/application-database-metadata-provider db-id)
        table (lib.metadata/table metadata-provider table-id)
        query (lib/query metadata-provider table)
        field (lib.metadata/field metadata-provider field-id)]
    (lib/filter query (lib/< field 18))))

(defn- mbql5-measure-definition
  "Create an MBQL 5 measure definition with a sum aggregation."
  [db-id table-id field-id]
  (let [metadata-provider (lib-be/application-database-metadata-provider db-id)
        table (lib.metadata/table metadata-provider table-id)
        query (lib/query metadata-provider table)
        field (lib.metadata/field metadata-provider field-id)]
    (lib/aggregate query (lib/sum field))))

(deftest measure-test
  ;; Measure.definition is a JSON-encoded MBQL query, which contains database, table, and field IDs - these need to be
  ;; converted to a portable form and read back in.
  ;; This test has a database, table and fields, that exist on both sides with different IDs, and expects a measure that
  ;; references those fields to be correctly loaded with the dest IDs.
  (testing "embedded MBQL in Measure :definition is portable"
    (let [serialized (atom nil)
          db1s       (atom nil)
          table1s    (atom nil)
          field1s    (atom nil)
          msr1s      (atom nil)
          user1s     (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (testing "serializing the original database, table, field and measure"
          (ts/with-db source-db
            (reset! db1s    (ts/create! :model/Database :name "my-db"))
            (reset! table1s (ts/create! :model/Table :name "sales" :db_id (:id @db1s)))
            (reset! field1s (ts/create! :model/Field :name "amount" :table_id (:id @table1s)))
            (reset! user1s  (ts/create! :model/User  :first_name "Tom" :last_name "Scholz" :email "tom@bost.on"))
            (reset! msr1s   (ts/create! :model/Measure :name "Total Sales"
                                        :definition (mbql5-measure-definition (:id @db1s) (:id @table1s) (:id @field1s))
                                        :creator_id (:id @user1s)))
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
        (testing "exported form is properly converted"
          (is (=? {:database "my-db"
                   :lib/type :mbql/query
                   :stages   [{:aggregation  [[:sum {} [:field {} ["my-db" nil "sales" "amount"]]]]
                               :source-table ["my-db" nil "sales"]}]}
                  (-> @serialized
                      (by-model "Measure")
                      first
                      :definition))))
        (testing "deserializing adjusts the IDs properly"
          (ts/with-db dest-db
            ;; A different database and tables, so the IDs don't match.
            (let [db2d    (ts/create! :model/Database :name "other-db")
                  table2d (ts/create! :model/Table    :name "orders" :db_id (:id db2d))
                  _       (ts/create! :model/Field    :name "subtotal" :table_id (:id table2d))
                  _       (ts/create! :model/User  :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")]
              ;; Load the serialized content.
              (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
              ;; Fetch the relevant bits
              (let [db1d    (t2/select-one :model/Database :name "my-db")
                    table1d (t2/select-one :model/Table :name "sales")
                    field1d (t2/select-one :model/Field :table_id (:id table1d) :name "amount")
                    msr1d   (t2/select-one :model/Measure :name "Total Sales")]
                (testing "the main Database, Table, and Field have different IDs now"
                  (is (pos-int? (:id db1d)))
                  (is (not= (:id @db1s) (:id db1d)))
                  (is (pos-int? (:id table1d)))
                  (is (not= (:id @table1s) (:id table1d)))
                  (is (pos-int? (:id field1d)))
                  (is (not= (:id @field1s) (:id field1d))))
                (is (not= (:definition @msr1s)
                          (:definition msr1d)))
                (testing "the Measure's definition is based on the new Database, Table, and Field IDs"
                  (is (=? {:lib/type :mbql/query
                           :stages   [{:source-table (:id table1d)
                                       :aggregation  [[:sum {} [:field {} (:id field1d)]]]}]
                           :database (:id db1d)}
                          (:definition msr1d))))))))))))

(deftest measure-referencing-measure-test
  ;; Test that a measure referencing another measure can be serialized and deserialized correctly.
  ;; The :measure clause in the definition should use entity_id for portability.
  (testing "measure referencing another measure round-trip"
    (let [serialized (atom nil)
          db1s       (atom nil)
          table1s    (atom nil)
          field1s    (atom nil)
          msr1s      (atom nil)
          msr2s      (atom nil)
          user1s     (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (testing "serializing measures where one references the other"
          (ts/with-db source-db
            (reset! db1s    (ts/create! :model/Database :name "my-db"))
            (reset! table1s (ts/create! :model/Table :name "sales" :db_id (:id @db1s)))
            (reset! field1s (ts/create! :model/Field :name "amount" :table_id (:id @table1s)))
            (reset! user1s  (ts/create! :model/User  :first_name "Tom" :last_name "Scholz" :email "tom@bost.on"))
            ;; Create base measure: sum(amount)
            (reset! msr1s   (ts/create! :model/Measure :name "Total Sales"
                                        :definition (mbql5-measure-definition (:id @db1s) (:id @table1s) (:id @field1s))
                                        :creator_id (:id @user1s)))
            ;; Create derived measure: base_measure * 2
            (let [mp (lib-be/application-database-metadata-provider (:id @db1s))
                  table (lib.metadata/table mp (:id @table1s))
                  query (lib/query mp table)
                  base-measure (lib.metadata/measure mp (:id @msr1s))
                  derived-definition (lib/aggregate query (lib/* base-measure 2))]
              (reset! msr2s (ts/create! :model/Measure :name "Double Sales"
                                        :definition derived-definition
                                        :creator_id (:id @user1s))))
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
        (testing "exported form has measure reference with entity_id"
          (let [derived-measure (first (filter #(= "Double Sales" (:name %)) (by-model @serialized "Measure")))]
            (is (=? {:definition {:stages [{:aggregation [[:* {} [:measure {} (:entity_id @msr1s)] 2]]}]}}
                    derived-measure))
            (is (= #{[:model/Measure (:entity_id @msr1s)]}
                   (set (serialization/import-mbql-dependencies (:definition derived-measure)))))))
        (testing "deserializing adjusts the measure IDs properly"
          (ts/with-db dest-db
            (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
            ;; Load the serialized content
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            ;; Fetch the relevant bits
            (let [db1d    (t2/select-one :model/Database :name "my-db")
                  table1d (t2/select-one :model/Table :name "sales")
                  ;; field1d (t2/select-one :model/Field :table_id (:id table1d) :name "amount")
                  msr1d   (t2/select-one :model/Measure :name "Total Sales")
                  msr2d   (t2/select-one :model/Measure :name "Double Sales")]
              (testing "both measures were loaded"
                (is (some? msr1d))
                (is (some? msr2d)))
              (testing "the derived measure's definition references the base measure by new ID"
                (is (=? {:lib/type :mbql/query
                         :stages   [{:source-table (:id table1d)
                                     :aggregation  [[:* {} [:measure {} (:id msr1d)] 2]]}]
                         :database (:id db1d)}
                        (:definition msr2d)))))))))))

(deftest measure-referencing-segment-test
  ;; Test that a measure referencing a segment can be serialized and deserialized correctly.
  ;; The :segment clause in the definition should use entity_id for portability.
  (testing "measure referencing a segment round-trip"
    (let [serialized (atom nil)
          db1s       (atom nil)
          table1s    (atom nil)
          field1s    (atom nil)
          seg1s      (atom nil)
          msr1s      (atom nil)
          user1s     (atom nil)
          db1d       (atom nil)
          table1d    (atom nil)
          field1d    (atom nil)
          seg1d      (atom nil)
          msr1d      (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (testing "serializing measure that references a segment"
          (ts/with-db source-db
            (reset! db1s    (ts/create! :model/Database :name "my-db"))
            (reset! table1s (ts/create! :model/Table :name "products" :db_id (:id @db1s)))
            (reset! field1s (ts/create! :model/Field :name "price" :table_id (:id @table1s)))
            (reset! user1s  (ts/create! :model/User  :first_name "Tom" :last_name "Scholz" :email "tom@bost.on"))
            ;; Create segment: price > 100
            (reset! seg1s   (ts/create! :model/Segment :name "Expensive"
                                        :definition (let [mp (lib-be/application-database-metadata-provider (:id @db1s))]
                                                      (-> (lib/query mp (lib.metadata/table mp (:id @table1s)))
                                                          (lib/filter (lib/> (lib.metadata/field mp (:id @field1s)) 100))))
                                        :creator_id (:id @user1s)))
            ;; Create measure: count-where(segment)
            (let [mp (lib-be/application-database-metadata-provider (:id @db1s))
                  table (lib.metadata/table mp (:id @table1s))
                  query (lib/query mp table)
                  segment (lib.metadata/segment mp (:id @seg1s))
                  measure-definition (lib/aggregate query (lib/count-where segment))]
              (reset! msr1s (ts/create! :model/Measure :name "Expensive Count"
                                        :definition measure-definition
                                        :creator_id (:id @user1s))))
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
        (testing "exported form has segment reference with entity_id"
          (let [measure (first (by-model @serialized "Measure"))]
            (is (=? {:definition {:stages [{:aggregation [[:count-where {} [:segment {} (:entity_id @seg1s)]]]}]}}
                    measure))))
        (testing "deserializing adjusts the segment IDs properly"
          (ts/with-db dest-db
            (reset! user1s (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on"))
            ;; Load the serialized content
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            ;; Fetch the relevant bits
            (reset! db1d    (t2/select-one :model/Database :name "my-db"))
            (reset! table1d (t2/select-one :model/Table :name "products"))
            (reset! field1d (t2/select-one :model/Field :table_id (:id @table1d) :name "price"))
            (reset! seg1d   (t2/select-one :model/Segment :name "Expensive"))
            (reset! msr1d   (t2/select-one :model/Measure :name "Expensive Count"))
            (testing "segment and measure were loaded"
              (is (some? @seg1d))
              (is (some? @msr1d)))
            (testing "the measure's definition references the segment by new ID"
              (is (=? {:lib/type :mbql/query
                       :stages   [{:source-table (:id @table1d)
                                   :aggregation  [[:count-where {} [:segment {} (:id @seg1d)]]]}]
                       :database (:id @db1d)}
                      (:definition @msr1d))))))))))

;; full serdes round-trip: source graph, export, load, then cross-check remapped IDs -- one indivisible flow
#_{:clj-kondo/ignore [:metabase/i-like-making-cams-eyes-bleed-with-horrifically-long-tests]}
(deftest dashboard-card-test
  ;; DashboardCard.parameter_mappings and Card.parameter_mappings are JSON-encoded lists of parameter maps, which
  ;; contain field IDs - these need to be converted to a portable form and read back in.
  ;; DashboardCard.visualization_settings contains JSON with several places where IDs are embedded.
  ;; This test has a database, table and fields, that exist on both sides with different IDs, and expects a Card and
  ;; DashboardCard to be correctly loaded with the dest IDs.
  (testing "parameter_mappings are portable"
    (let [serialized (atom nil)
          coll1s     (atom nil)
          db1s       (atom nil)
          table1s    (atom nil)
          field1s    (atom nil)
          field2s    (atom nil)
          field3s    (atom nil)
          field4s    (atom nil)
          dash1s     (atom nil)
          dash2s     (atom nil)
          tab2s      (atom nil)
          card1s     (atom nil)
          dashcard1s (atom nil)
          user1s     (atom nil)
          db1d       (atom nil)
          table1d    (atom nil)
          field1d    (atom nil)
          field2d    (atom nil)
          user1d     (atom nil)
          dash1d     (atom nil)
          tab2d      (atom nil)
          card1d     (atom nil)
          dashcard1d (atom nil)
          db2d       (atom nil)
          table2d    (atom nil)
          field3d    (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (testing "serializing the original database, table, field and card"
          (ts/with-db source-db
            (reset! coll1s   (ts/create! :model/Collection :name "pop! minis"))
            (reset! db1s     (ts/create! :model/Database :name "my-db"))
            (reset! table1s  (ts/create! :model/Table :name "orders" :db_id (:id @db1s)))
            (reset! field1s  (ts/create! :model/Field :name "subtotal" :table_id (:id @table1s)))
            (reset! field2s  (ts/create! :model/Field :name "invoice" :table_id (:id @table1s)))
            (reset! field3s  (ts/create! :model/Field :name "discount" :table_id (:id @table1s)))
            (reset! field4s  (ts/create! :model/Field :name "quantity" :table_id (:id @table1s)))
            (reset! user1s   (ts/create! :model/User  :first_name "Tom" :last_name "Scholz" :email "tom@bost.on"))
            (reset! dash1s   (ts/create! :model/Dashboard :name "My Dashboard" :collection_id (:id @coll1s) :creator_id (:id @user1s)))
            (reset! dash2s   (ts/create! :model/Dashboard :name "Linked dashboard" :collection_id (:id @coll1s) :creator_id (:id @user1s)))
            (reset! tab2s    (ts/create! :model/DashboardTab :name "Tab for dash2" :dashboard_id (:id @dash2s) :position 0))
            (let [columns           [{:name     "SOME_FIELD"
                                      :fieldRef [:field (:id @field1s) nil]
                                      :enabled  true}
                                     {:name     "sum"
                                      :fieldRef [:field "sum" {:base-type :type/Float}]
                                      :enabled  true}
                                     {:name     "count"
                                      :fieldRef [:field "count" {:base-type :type/BigInteger}]
                                      :enabled  true}
                                     {:name     "Average order total"
                                      :fieldRef [:field "Average order total" {:base-type :type/Float}]
                                      :enabled  true}]
                  mapping-id        (json/encode [:dimension [:field (:id @field2s) {:source-field (:id @field1s)}]])
                  mapping-dimension [:dimension [:field (:id @field2s) {:source-field (:id @field1s)}]]]
              (reset! card1s   (ts/create! :model/Card :name "The Card" :database_id (:id @db1s) :table_id (:id @table1s)
                                           :collection_id (:id @coll1s) :creator_id (:id @user1s)
                                           :visualization_settings
                                           {:table.pivot_column "SOURCE"
                                            :table.cell_column  "sum"
                                            :table.columns      columns
                                            :column_settings {(json/encode [:ref [:field (:id @field2s) nil]]) {:column_title "Locus"}}}
                                           :parameter_mappings [{:parameter_id "12345678"
                                                                 :target       [:dimension [:field (:id @field1s) {:source-field (:id @field2s)}]]}]))
              (reset! dashcard1s (ts/create! :model/DashboardCard :dashboard_id (:id @dash1s) :card_id (:id @card1s)
                                             :visualization_settings
                                             {:table.pivot_column "SOURCE"
                                              :table.cell_column  "sum"
                                              :table.columns      columns
                                              :column_settings
                                              {(json/encode [:ref [:field (:id @field1s) nil]])
                                               {:click_behavior {:type     "link"
                                                                 :linkType "dashboard"
                                                                 :targetId (:id @dash2s)
                                                                 :tabId    (:id @tab2s)}}
                                               (json/encode [:ref [:field (:id @field2s) nil]])
                                               {:column_title "Locus"
                                                :click_behavior
                                                {:type     "link"
                                                 :linkType "question"
                                                 :targetId (:id @card1s)
                                                 :parameterMapping
                                                 {mapping-id {:id     mapping-id
                                                              :source {:type "column" :id "Category_ID" :name "Category ID"}
                                                              :target {:type "dimension" :id mapping-id :dimension mapping-dimension}}}}}
                                               (json/encode [:ref [:field (:id @field3s) nil]])
                                               {:click_behavior
                                                {:type     "link"
                                                 :linkType "question"
                                                 :targetId (:id @card1s)
                                                 :parameterMapping
                                                 {"qweqwe" {:id     "qweqwe"
                                                            :source {:id "DISCOUNT" :name "Discount" :type "column"}
                                                            :target {:id "amount_between" :type "variable"}}}}}
                                               (json/encode [:ref [:field (:id @field4s) nil]])
                                               {:click_behavior
                                                {:type     "link"
                                                 :linkType "url"
                                                 :linkTemplate "https://example.com/order/{{QUANTITY}}"}}}
                                              :click_behavior     {:type     "link"
                                                                   :linkType "question"
                                                                   :targetId (:id @card1s)}}
                                             :parameter_mappings [{:parameter_id "deadbeef"
                                                                   :card_id      (:id @card1s)
                                                                   :target       [:dimension [:field (:id @field1s) {:source-field (:id @field2s)}]]}])))
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))
            (let [card (-> @serialized (by-model "Card") first)
                  dash (->> (by-model @serialized "Dashboard")
                            (filter #(= (:entity_id @dash1s) (:entity_id %)))
                            first)]
              (testing "exported :parameter_mappings are properly converted"
                (is (= [{:parameter_id "12345678"
                         :target       [:dimension [:field ["my-db" nil "orders" "subtotal"]
                                                    {:source-field ["my-db" nil "orders" "invoice"]}]]}]
                       (:parameter_mappings card)))
                (is (=? [{:parameter_mappings [{:parameter_id "deadbeef"
                                                :card_id      (:entity_id @card1s)
                                                :target       [:dimension [:field ["my-db" nil "orders" "subtotal"]
                                                                           {:source-field ["my-db" nil "orders" "invoice"]}]]}]}]
                        (:dashcards dash))))
              (testing "exported :visualization_settings are properly converted"
                (let [exp-card     {:table.pivot_column "SOURCE"
                                    :table.cell_column  "sum"
                                    :table.columns
                                    [{:name     "SOME_FIELD"
                                      :fieldRef [:field ["my-db" nil "orders" "subtotal"] nil]
                                      :enabled  true}
                                     {:name     "sum"
                                      :fieldRef [:field "sum" {:base-type :type/Float}]
                                      :enabled  true}
                                     {:name     "count"
                                      :fieldRef [:field "count" {:base-type :type/BigInteger}]
                                      :enabled  true}
                                     {:name     "Average order total"
                                      :fieldRef [:field "Average order total" {:base-type :type/Float}]
                                      :enabled  true}]
                                    :column_settings
                                    {"[\"ref\",[\"field\",[\"my-db\",null,\"orders\",\"invoice\"],null]]" {:column_title "Locus"}}}
                      dimension    [:dimension [:field ["my-db" nil "orders" "invoice"] {:source-field ["my-db" nil "orders" "subtotal"]}]]
                      dimension-id (json/encode [:dimension [:field [:my-db nil :orders :invoice] {:source-field [:my-db nil :orders :subtotal]}]])
                      exp-dashcard (-> exp-card
                                       (assoc :click_behavior {:type     "link"
                                                               :linkType "question"
                                                               :targetId (:entity_id @card1s)})
                                       (assoc-in [:column_settings
                                                  (json/encode [:ref [:field [:my-db nil :orders :subtotal] nil]])
                                                  :click_behavior]
                                                 {:type     "link"
                                                  :linkType "dashboard"
                                                  :targetId (:entity_id @dash2s)
                                                  :tabId    (:entity_id @tab2s)})
                                       (assoc-in [:column_settings
                                                  (json/encode [:ref [:field [:my-db nil :orders :invoice] nil]])
                                                  :click_behavior]
                                                 {:type     "link"
                                                  :linkType "question"
                                                  :targetId (:entity_id @card1s)
                                                  :parameterMapping
                                                  {dimension-id
                                                   {:id     dimension-id
                                                    :source {:type "column" :id "Category_ID" :name "Category ID"}
                                                    :target {:type "dimension" :id dimension-id :dimension dimension}}}})
                                       (assoc-in [:column_settings
                                                  (json/encode [:ref [:field [:my-db nil :orders :discount] nil]])
                                                  :click_behavior]
                                                 {:type "link"
                                                  :linkType "question"
                                                  :targetId (:entity_id @card1s)
                                                  :parameterMapping
                                                  {"qweqwe" {:id "qweqwe"
                                                             :source {:id "DISCOUNT" :name "Discount" :type "column"}
                                                             :target {:id "amount_between" :type "variable"}}}})
                                       (assoc-in [:column_settings
                                                  (json/encode [:ref [:field [:my-db nil :orders :quantity] nil]])
                                                  :click_behavior]
                                                 {:type     "link"
                                                  :linkType "url"
                                                  :linkTemplate "https://example.com/order/{{QUANTITY}}"}))]
                  (is (= exp-card
                         (:visualization_settings card)))
                  (is (= exp-dashcard
                         (-> dash :dashcards first :visualization_settings))))))))
        (testing "deserializing adjusts the IDs properly"
          (ts/with-db dest-db
            ;; A different database and tables, so the IDs don't match.
            (reset! db2d    (ts/create! :model/Database :name "other-db"))
            (reset! table2d (ts/create! :model/Table    :name "customers" :db_id (:id @db2d)))
            (reset! field3d (ts/create! :model/Field    :name "age" :table_id (:id @table2d)))
            (ts/create! :model/Field :name "name" :table_id (:id @table2d))
            (ts/create! :model/Field :name "address" :table_id (:id @table2d))
            (reset! user1d  (ts/create! :model/User  :first_name "Tom" :last_name "Scholz" :email "tom@bost.on"))
            ;; Load the serialized content.
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            ;; Fetch the relevant bits
            (reset! db1d       (t2/select-one :model/Database :name "my-db"))
            (reset! table1d    (t2/select-one :model/Table :name "orders"))
            (reset! field1d    (t2/select-one :model/Field :table_id (:id @table1d) :name "subtotal"))
            (reset! field2d    (t2/select-one :model/Field :table_id (:id @table1d) :name "invoice"))
            (reset! dash1d     (t2/select-one :model/Dashboard :name "My Dashboard"))
            (reset! tab2d      (t2/select-one :model/DashboardTab :name "Tab for dash2"))
            (reset! card1d     (t2/select-one :model/Card :name "The Card"))
            (reset! dashcard1d (t2/select-one :model/DashboardCard :card_id (:id @card1d) :dashboard_id (:id @dash1d)))
            (testing "the main Database, Table, and Field have different IDs now"
              (is (not= (:id @db1s) (:id @db1d)))
              (is (not= (:id @table1s) (:id @table1d)))
              (is (not= (:id @field1s) (:id @field1d)))
              (is (not= (:id @field2s) (:id @field2d))))
            (is (not= (:parameter_mappings @dashcard1s)
                      (:parameter_mappings @dashcard1d)))
            (is (not= (:parameter_mappings @card1s)
                      (:parameter_mappings @card1d)))
            (testing "Card.parameter_mappings are based on the new Field IDs"
              (is (= [{:parameter_id "12345678"
                       :target       [:dimension [:field (:id @field1d) {:source-field (:id @field2d)}]]}]
                     (:parameter_mappings @card1d))))
            (testing "DashboardCard.parameter_mappings are based on the new Field IDs"
              (is (= [{:parameter_id "deadbeef"
                       :card_id      (:id @card1d)
                       :target       [:dimension [:field (:id @field1d) {:source-field (:id @field2d)}]]}]
                     (:parameter_mappings @dashcard1d))))
            (testing "DashboardTab was exported even though he wasn't mentioned by click_behavior"
              (is (= (:entity_id @tab2s) (:entity_id @tab2d)))
              (let [settings (-> @dashcard1d :visualization_settings :column_settings)
                    setting  (get settings (json/encode [:ref [:field (:id @field1d) nil]]))]
                (is (= (:id @tab2d)
                       (-> setting :click_behavior :tabId)))))))))))

(deftest timelines-test
  (testing "timelines"
    (let [serialized (atom nil)
          coll1s     (atom nil)
          user1s     (atom nil)
          timeline1s (atom nil)
          event1s    (atom nil)
          event2s    (atom nil)
          timeline2s (atom nil)
          event3s    (atom nil)

          coll1d     (atom nil)
          user1d     (atom nil)
          timeline1d (atom nil)
          timeline2d (atom nil)
          event2d    (atom nil)
          eventsT1   (atom nil)
          eventsT2   (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (testing "serialize correctly"
          (ts/with-db source-db
            (reset! coll1s     (ts/create! :model/Collection :name "col1"))
            (reset! user1s     (ts/create! :model/User  :first_name "Tom" :last_name "Scholz" :email "tom@bost.on"))
            (reset! timeline1s (ts/create! :model/Timeline :name "Some events" :creator_id (:id @user1s)
                                           :collection_id (:id @coll1s)))
            (reset! event1s    (ts/create! :model/TimelineEvent :name "First thing"  :timeline_id (:id @timeline1s)
                                           :creator_id (:id @user1s) :timezone "America/New_York"
                                           :timestamp (t/local-date 2022 11 3)))
            (reset! event2s    (ts/create! :model/TimelineEvent :name "Second thing" :timeline_id (:id @timeline1s)
                                           :creator_id (:id @user1s) :timezone "America/New_York"
                                           :timestamp (t/local-date 2022 11 8)))
            (reset! timeline2s (ts/create! :model/Timeline :name "More events" :creator_id (:id @user1s)
                                           :collection_id (:id @coll1s)))
            (reset! event3s    (ts/create! :model/TimelineEvent :name "Different event"  :timeline_id (:id @timeline2s)
                                           :creator_id (:id @user1s) :timezone "America/New_York"
                                           :time_matters true :timestamp (t/offset-date-time 2022 10 31 19 00 00)))
            (testing "expecting 3 events"
              (is (= 3 (t2/count :model/TimelineEvent))))
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))
            (let [timelines (by-model @serialized "Timeline")
                  timeline1 (first (filter #(= (:entity_id %) (:entity_id @timeline1s)) timelines))
                  timeline2 (first (filter #(= (:entity_id %) (:entity_id @timeline2s)) timelines))]
              (testing "with inline :events"
                (is (malli= [:map
                             [:serdes/meta                  [:= [{:model "Timeline"}]]]
                             [:collection_id                [:= (:entity_id @coll1s)]]
                             [:name                         [:= "Some events"]]
                             [:creator_id                   [:= "tom@bost.on"]]
                             [:entity_id                    [:= (:entity_id timeline1)]]
                             [:description {:optional true} [:maybe :string]]
                             [:events                       [:sequential
                                                             [:map
                                                              [:entity_id                    :string]
                                                              [:timezone                     :string]
                                                              [:time_matters                 :boolean]
                                                              [:name                         :string]
                                                              [:archived {:optional true}    :boolean]
                                                              [:description {:optional true} [:maybe :string]]
                                                              [:creator_id                   :string]
                                                              [:timestamp                    :string]
                                                              [:icon {:optional true}        [:maybe :string]]]]]
                             [:icon {:optional true}          [:maybe :string]]]
                            timeline1))
                (is (= 2 (-> timeline1 :events count)))
                (is (= 1 (-> timeline2 :events count)))))))
        (testing "deserializing merges events properly"
          (ts/with-db dest-db
            ;; The collection, timeline 1 and event 2 already exist. Event 1, plus timeline 2 and its event 3, are new.
            (reset! user1d     (ts/create! :model/User  :first_name "Tom" :last_name "Scholz" :email "tom@bost.on"))
            (reset! coll1d     (ts/create! :model/Collection :name "col1" :entity_id (:entity_id @coll1s)))
            (reset! timeline1d (ts/create! :model/Timeline :name "Some events" :creator_id (:id @user1d)
                                           :entity_id (:entity_id @timeline1s)
                                           :collection_id (:id @coll1d)))
            (reset! event2d (ts/create! :model/TimelineEvent
                                        :name        "Second thing with different name"
                                        :timeline_id (:id @timeline1d)
                                        :entity_id   (:entity_id @event2s)
                                        :timestamp   (:timestamp @event2s)
                                        :creator_id  (:id @user1d)
                                        :timezone    "America/New_York"))
            ;; Load the serialized content.
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            ;; Fetch the relevant bits
            (reset! timeline2d (t2/select-one :model/Timeline :entity_id (:entity_id @timeline2s)))
            (reset! eventsT1   (t2/select :model/TimelineEvent :timeline_id (:id @timeline1d)))
            (reset! eventsT2   (t2/select :model/TimelineEvent :timeline_id (:id @timeline2d)))
            (testing "no duplication - there are two timelines with the right event counts"
              (is (some? @timeline2d))
              (is (= 2 (count @eventsT1)))
              (is (= 1 (count @eventsT2))))
            (testing "resulting events match up"
              (let [[event1 event2] (sort-by :timestamp @eventsT1)]
                (is (= (:id @event2d) (:id event2))
                    "the matching event keeps its local ID")
                (is (= (map :entity_id [@event1s @event2s @event3s])
                       (map :entity_id [event1 event2 (first @eventsT2)])))
                (is (= (:timestamp @event1s) (:timestamp event1)))
                (is (= (:timestamp @event2s) (:timestamp event2)))
                (is (= (:timestamp @event3s)
                       (:timestamp (first @eventsT2))))
                (is (= (:name @event2s)
                       (:name event2))
                    "existing event name should be updated")))))))))

(deftest legacy-timeline-events-without-entity-ids-test
  (testing "timeline archives created before event entity IDs still import their events"
    (mt/with-empty-h2-app-db!
      (ts/with-temp-dpc [:model/User {user-id :id email :email} {}]
        (let [timeline-eid (u/generate-nano-id)
              timeline     {:serdes/meta [{:model "Timeline" :id timeline-eid}]
                            :entity_id   timeline-eid
                            :name        "Bird migrations"
                            :icon        "star"
                            :creator_id  email
                            :created_at  "2027-01-01T00:00:00Z"
                            :events      [{:serdes/meta  [{:model "TimelineEvent" :id nil :label "swallows_return"}]
                                           :name         "Swallows return"
                                           :icon         "star"
                                           :creator_id   email
                                           :created_at   "2027-01-01T00:00:00Z"
                                           :timestamp    "2027-04-20T00:00:00Z"
                                           :time_matters false
                                           :timezone     "UTC"}]}]
          (serdes.load/load-metabase! (ts/ingestion-in-memory [timeline]))
          (let [timeline-id (t2/select-one-pk :model/Timeline :entity_id timeline-eid)
                [event]     (t2/select :model/TimelineEvent :timeline_id timeline-id)]
            (is (= 1 (t2/count :model/TimelineEvent :timeline_id timeline-id)))
            (is (=? {:name         "Swallows return"
                     :creator_id   user-id
                     :timestamp    (t/offset-date-time "2027-04-20T00:00:00Z")
                     :time_matters false
                     :timezone     "UTC"
                     :entity_id    #(and (string? %) (= 21 (count %)))}
                    event))))))))

(deftest users-test
  ;; Users are serialized as their email address. If a corresponding user is found during deserialization, its ID is
  ;; used. However, if no such user exists, a new one is created with mostly blank fields.
  (testing "existing users are found and used; missing users are created on the fly"
    (let [serialized (atom nil)
          user1s     (atom nil)
          user2s     (atom nil)
          dash1s     (atom nil)
          dash2s     (atom nil)
          user1d     (atom nil)
          dash1d     (atom nil)
          dash2d     (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (testing "serializing the original entities"
          (ts/with-db source-db
            (reset! user1s     (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on"))
            (reset! user2s     (ts/create! :model/User :first_name "Neil"  :last_name "Peart"   :email "neil@rush.yyz"))
            (reset! dash1s     (ts/create! :model/Dashboard :name "My Dashboard" :creator_id (:id @user1s)))
            (reset! dash2s     (ts/create! :model/Dashboard :name "Linked dashboard" :creator_id (:id @user2s)))
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
        (testing "deserializing finds the matching user and synthesizes the missing one"
          (ts/with-db dest-db
            ;; Create another random user to change the user IDs.
            (ts/create! :model/User   :first_name "Gideon" :last_name "Nav" :email "griddle@ninth.tomb")
            ;; Likewise, create some other dashboards.
            (ts/create! :model/Dashboard :name "Other dashboard A")
            (ts/create! :model/Dashboard :name "Other dashboard B")
            (ts/create! :model/Dashboard :name "Other dashboard C")
            (reset! user1d  (ts/create! :model/User  :first_name "Tom" :last_name "Scholz" :email "tom@bost.on"))
            ;; Load the serialized content.
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (reset! dash1d (t2/select-one :model/Dashboard :name "My Dashboard"))
            (reset! dash2d (t2/select-one :model/Dashboard :name "Linked dashboard"))
            (testing "the Dashboards and Users have different IDs now"
              (is (not= (:id @dash1s) (:id @dash1d)))
              (is (not= (:id @dash2s) (:id @dash2d)))
              (is (not= (:id @user1s) (:id @user1d))))
            (testing "both existing User and the new one are set up properly"
              (is (= (:id @user1d) (:creator_id @dash1d)))
              (let [user2d-id (:creator_id @dash2d)
                    user2d    (t2/select-one [:model/User :email :is_active] :id user2d-id)]
                (is (= (:email @user2s) (:email user2d)))
                (is (false? (:is_active user2d)))))))))))

(deftest field-values-test
  ;; FieldValues are a bit special - they map 1-1 with Fields but are a separate table serialized separately.
  ;; The main special thing to test here is that the custom load-find-local correctly finds an existing FieldValues.
  ;; This test creates:
  ;; - in src: a database, table, and two fields each with field values.
  ;; - in dst: a different database, table and field, to fiddle the IDs; plus the same database, table, both fields, but
  ;;   only one FieldValues. The existing and new FieldValues should both work correctly.
  ;; Another thing tested here is that the :field_id is properly reconstructed from the serdes path.
  (testing "FieldValues are portable"
    (let [serialized (atom nil)
          db1s       (atom nil)
          table1s    (atom nil)
          field1s    (atom nil)
          field2s    (atom nil)
          fv1s       (atom nil)
          fv2s       (atom nil)

          db1d       (atom nil)
          table1d    (atom nil)
          field1d    (atom nil)
          field2d    (atom nil)
          fv1d       (atom nil)
          fv2d       (atom nil)
          db2d       (atom nil)
          table2d    (atom nil)
          field3d    (atom nil)]
      (testing "serializing the original database, table, field and fieldvalues"
        (mt/with-empty-h2-app-db!
          (reset! db1s     (ts/create! :model/Database :name "my-db"))
          (reset! table1s  (ts/create! :model/Table :name "CUSTOMERS" :db_id (:id @db1s)))
          (reset! field1s  (ts/create! :model/Field :name "STATE" :table_id (:id @table1s)))
          (reset! field2s  (ts/create! :model/Field :name "CATEGORY" :table_id (:id @table1s)))
          (reset! fv1s     (ts/create! :model/FieldValues :field_id (:id @field1s) :values ["AZ" "CA" "NY" "TX"]))
          (reset! fv2s     (ts/create! :model/FieldValues :field_id (:id @field2s)
                                       :values ["CONSTRUCTION" "DAYLIGHTING" "DELIVERY" "HAULING"]))
          (reset! serialized (into [] (serdes.extract/extract {:include-h2? true :include-field-values true})))
          (testing "the expected fields are serialized"
            (is (= 1
                   (->> @serialized
                        (filter #(= (serialization/key-of %)
                                    [:model/Field ["test-data (h2)" "PUBLIC" "VENUES" "NAME"]]))
                        count))))
          (testing "FieldValues are serialized under their fields, with their own ID always 0"
            (let [fvs (by-model @serialized "FieldValues")]
              (is (= #{["my-db" nil "CUSTOMERS" "STATE"]
                       ["my-db" nil "CUSTOMERS" "CATEGORY"]}
                     (->> fvs
                          (map :field_id)
                          (filter #(= "my-db" (first %)))
                          set)))))))
      (testing "deserializing finds existing FieldValues properly"
        (mt/with-empty-h2-app-db!
          ;; A different database and tables, so the IDs don't match.
          (reset! db2d    (ts/create! :model/Database :name "other-db"))
          (reset! table2d (ts/create! :model/Table    :name "ORDERS" :db_id (:id @db2d)))
          (reset! field3d (ts/create! :model/Field    :name "SUBTOTAL" :table_id (:id @table2d)))
          (ts/create! :model/Field :name "DISCOUNT" :table_id (:id @table2d))
          (ts/create! :model/Field :name "UNITS"    :table_id (:id @table2d))
          ;; Now the database, table, fields and *one* of the FieldValues from the src side.
          (reset! db1d     (ts/create! :model/Database :name "my-db"))
          (reset! table1d  (ts/create! :model/Table :name "CUSTOMERS" :db_id (:id @db1d)))
          (reset! field1d  (ts/create! :model/Field :name "STATE" :table_id (:id @table1d)))
          (reset! field2d  (ts/create! :model/Field :name "CATEGORY" :table_id (:id @table1d)))
          ;; The :values are different here; they should get overwritten by the update.
          (reset! fv1d     (ts/create! :model/FieldValues :field_id (:id @field1d) :values ["WA" "NC" "NM" "WI"]))
          ;; Load the serialized content.
          (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
          ;; Fetch the relevant bits
          (reset! fv1d (t2/select-one :model/FieldValues :field_id (:id @field1d)))
          (reset! fv2d (t2/select-one :model/FieldValues :field_id (:id @field2d)))
          (testing "the main Database, Table, and Field have different IDs now"
            (is (not= (:id @db1s)    (:id @db1d)))
            (is (not= (:id @table1s) (:id @table1d)))
            (is (not= (:id @field1s) (:id @field1d)))
            (is (not= (:id @field2s) (:id @field2d))))
          (testing "there are 2 FieldValues defined under fields of table1d"
            (let [fields (t2/select-pks-set :model/Field :table_id (:id @table1d))]
              (is (= 2 (t2/count :model/FieldValues :field_id [:in fields])))))
          (testing "existing FieldValues are properly found and updated"
            (is (= (set (:values @fv1s)) (set (:values @fv1d)))))
          (testing "new FieldValues are properly added"
            (is (= (dissoc @fv2s :id :field_id :created_at :updated_at :last_used_at)
                   (dissoc @fv2d :id :field_id :created_at :updated_at :last_used_at)))))))))

(deftest table-publishing-round-trip-test
  ;; Tests that is_published and collection_id survive a round-trip through serialization.
  ;; The collection_id FK transform converts DB id to entity_id and back.
  (testing "published table with collection_id survives round-trip"
    (let [serialized (atom nil)
          db1s       (atom nil)
          table1s    (atom nil)
          coll1s     (atom nil)
          table2s    (atom nil)

          db1d       (atom nil)
          table1d    (atom nil)
          coll1d     (atom nil)
          table2d    (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (testing "serializing published tables"
          (ts/with-db source-db
            (reset! db1s    (ts/create! :model/Database :name "my-db"))
            (reset! coll1s  (ts/create! :model/Collection :name "Publishing Collection"))
            (reset! table1s (ts/create! :model/Table :name "published_table" :db_id (:id @db1s)))
            (ts/create! :model/TableUserSettings :table_id (:id @table1s)
                        :is_published true :collection_id (:id @coll1s))
            (reset! table2s (ts/create! :model/Table :name "unpublished_table" :db_id (:id @db1s)))
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
        (testing "serialized form has collection entity_id, not DB id"
          (let [pub-settings (->> @serialized
                                  (filter #(and (-> % :serdes/meta last :model (= "TableUserSettings"))
                                                (= (last (:table_id %)) "published_table")))
                                  first)]
            (is (true? (:is_published pub-settings)))
            (is (= (:entity_id @coll1s) (:collection_id pub-settings)))))
        (testing "deserializing restores collection_id correctly"
          (ts/with-db dest-db
            ;; Load the serialized content
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            ;; Fetch the relevant bits
            (reset! db1d    (t2/select-one :model/Database :name "my-db"))
            (reset! coll1d  (t2/select-one :model/Collection :name "Publishing Collection"))
            (reset! table1d (t2/select-one :model/Table :name "published_table" :db_id (:id @db1d)))
            (reset! table2d (t2/select-one :model/Table :name "unpublished_table" :db_id (:id @db1d)))
            (testing "published table has correct is_published and collection_id"
              (is (=? {:is_published true :collection_id (:id @coll1d)}
                      (t2/select-one :model/TableUserSettings :table_id (:id @table1d)))))
            (testing "unpublished table has no published settings and no collection"
              (is (nil? (t2/select-one :model/TableUserSettings :table_id (:id @table2d)))))))))))

(deftest required-filter-and-default-segment-round-trip-test
  (testing "the required filter field, its default and the default segment survive a round trip into a fresh instance"
    (let [serialized (atom nil)
          rule       {:type "relative-date" :value -30 :unit "day"}
          old-time   (t/offset-date-time 2020 1 1 0 0 0 0 (t/zone-offset 0))]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db      (ts/create! :model/Database :name "my-db")
                table   (ts/create! :model/Table :name "orders" :db_id (:id db))
                field   (ts/create! :model/Field :name "created_at" :table_id (:id table)
                                    :base_type :type/DateTime)
                segment (ts/create! :model/Segment :name "Not deleted" :table_id (:id table)
                                    :definition (mbql5-segment-definition (:id db) (:id table) (:id field)))
                rule-columns {:required_filter_field_id (:id field)
                              :required_filter_default  rule
                              :required_filter_set_at   old-time}]
            (t2/update! :model/Table :id (:id table) rule-columns)
            (ts/create! :model/TableUserSettings
                        (assoc rule-columns :table_id (:id table) :default_segment_id (:id segment)))
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))
            (testing "the field exports as its path, the segment by entity id, and the time of the rule not at all"
              (let [field-ref ["my-db" nil "orders" "created_at"]
                    entity    (m/find-first #(= "orders" (:name %)) (by-model @serialized "Table"))
                    settings  (m/find-first #(= "orders" (last (:table_id %)))
                                            (by-model @serialized "TableUserSettings"))]
                (is (=? {:required_filter_field_id field-ref :required_filter_default rule} entity))
                (is (=? {:required_filter_field_id field-ref :required_filter_default rule
                         :default_segment_id       (:entity_id segment)}
                        settings))
                (is (not-any? #(contains? % :required_filter_set_at) [entity settings]))))))
        (ts/with-db dest-db
          (ts/create! :model/Database :name "other-db")
          (let [before   (t/minus (t/offset-date-time) (t/seconds 1))
                _        (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
                table    (t2/select-one :model/Table :name "orders")
                field-id (t2/select-one-pk :model/Field :table_id (:id table) :name "created_at")
                settings (t2/select-one :model/TableUserSettings :table_id (:id table))
                expected {:required_filter_field_id field-id
                          :required_filter_default  rule
                          :required_filter_set_at   #(t/after? % before)}]
            (testing "the import resolves the field and the segment, and sets the time of the rule to the import time"
              (is (=? expected table))
              (is (=? (assoc expected :default_segment_id (t2/select-one-pk :model/Segment :name "Not deleted"))
                      settings)))
            (testing "an import that keeps the field keeps the time of the rule"
              (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
              (is (= (:required_filter_set_at table)
                     (t2/select-one-fn :required_filter_set_at :model/Table :id (:id table))))
              (is (= (:required_filter_set_at settings)
                     (t2/select-one-fn :required_filter_set_at :model/TableUserSettings :table_id (:id table)))))
            (testing "an import of the Table alone sets the time of the rule when it changes the field"
              (let [other-id (:id (ts/create! :model/Field :name "updated_at" :table_id (:id table)
                                              :base_type :type/DateTime))
                    _        (t2/update! :model/Table :id (:id table) {:required_filter_field_id other-id
                                                                       :required_filter_set_at   old-time})
                    before   (t/minus (t/offset-date-time) (t/seconds 1))]
                (serdes.load/load-metabase!
                 (ts/ingestion-in-memory (remove #(= "TableUserSettings" (-> % :serdes/meta last :model)) @serialized)))
                (is (=? {:required_filter_field_id field-id :required_filter_set_at #(t/after? % before)}
                        (t2/select-one :model/Table :id (:id table))))))
            (testing "an import that clears the field clears the time of the rule"
              (let [orders? (fn [entity]
                              (case (-> entity :serdes/meta last :model)
                                "Table"             (= "orders" (:name entity))
                                "TableUserSettings" (= "orders" (last (:table_id entity)))
                                false))
                    cleared (mapv #(cond-> %
                                     (orders? %) (assoc :required_filter_field_id nil :required_filter_default nil))
                                  @serialized)]
                (serdes.load/load-metabase! (ts/ingestion-in-memory cleared))
                (is (=? {:required_filter_field_id nil :required_filter_set_at nil}
                        (t2/select-one :model/Table :id (:id table))))
                (let [row (t2/select-one :model/TableUserSettings :table_id (:id table))]
                  (is (some? row))
                  (is (=? {:required_filter_field_id nil :required_filter_set_at nil} row)))))))))))

(deftest included-timeline-with-missing-collection-fails-import-test
  (testing "a question cannot import before its included timeline's dependencies, even if the timeline exists locally"
    (mt/with-empty-h2-app-db!
      (ts/with-temp-dpc [:model/User     {user-id :id email :email} {}
                         :model/Database {db-name :name}            {:engine :postgres}
                         :model/Timeline {timeline-eid :entity_id}  {:creator_id user-id}]
        (let [card-eid       (u/generate-nano-id)
              collection-eid (u/generate-nano-id)
              card-path      [{:model "Card" :id card-eid}]
              timeline-path  [{:model "Timeline" :id timeline-eid}]
              archive        (ts/ingestion-in-memory
                              [{:serdes/meta           card-path
                                :entity_id             card-eid
                                :name                  "Question with events"
                                :created_at            (t/instant)
                                :creator_id            email
                                :database_id           db-name
                                :dataset_query         {:database db-name :type :native :native {:query "SELECT 1"}}
                                :display               :line
                                :visualization_settings {:timeline.selected_timeline_ids [timeline-eid]}}
                               {:serdes/meta   timeline-path
                                :entity_id     timeline-eid
                                :name          "Included timeline"
                                :collection_id collection-eid}])
              e              (try
                               (serdes.load/load-metabase! archive)
                               nil
                               (catch clojure.lang.ExceptionInfo e e))]
          (is (=? {:id collection-eid}
                  (some #(when (serialization/target-not-found? %) (ex-data %))
                        (take-while some? (iterate ex-cause e)))))
          (is (not (t2/exists? :model/Card :entity_id card-eid))))))))

(deftest bare-import-test
  ;; If the dependencies of an entity exist in the receiving database, they don't need to be in the export.
  ;; This tests that such an import will succeed, and that it still fails when the dependency is not found in
  ;; either location.
  (let [db1s       (atom nil)
        table1s    (atom nil)]
    (testing "loading a bare card"
      (mt/with-empty-h2-app-db!
        (reset! db1s    (ts/create! :model/Database :name "my-db"))
        (reset! table1s (ts/create! :model/Table :name "CUSTOMERS" :db_id (:id @db1s)))
        (ts/create! :model/Field :name "STATE" :table_id (:id @table1s))
        (ts/create! :model/User :first_name "Geddy" :last_name "Lee"     :email "glee@rush.yyz")
        (testing "depending on existing values works"
          (let [ingestion (ts/ingestion-in-memory [{:serdes/meta   [{:model "Card" :id "0123456789abcdef_0123"}]
                                                    :created_at    (t/instant)
                                                    :creator_id    "glee@rush.yyz"
                                                    :database_id   "my-db"
                                                    :dataset_query {:lib/type :mbql/query :database "my-db" :stages [{:lib/type :mbql.stage/mbql :source-table ["my-db" nil "CUSTOMERS"]}]}
                                                    :display       :table
                                                    :entity_id     "0123456789abcdef_0123"
                                                    :type          :question
                                                    :card_schema   24
                                                    :name          "Some card"
                                                    :table_id      ["my-db" nil "CUSTOMERS"]
                                                    :visualization_settings {}}])]
            (is (some? (serdes.load/load-metabase! ingestion)))))
        (testing "depending on a nonexisting database creates a stub database"
          (let [ingestion (ts/ingestion-in-memory [{:serdes/meta   [{:model "Card" :id "0123456789abcdef_0123"}]
                                                    :created_at    (t/instant)
                                                    :creator_id    "glee@rush.yyz"
                                                    :database_id   "bad-db"
                                                    :dataset_query {:lib/type :mbql/query :database "bad-db" :stages [{:lib/type :mbql.stage/mbql :source-table ["bad-db" nil "CUSTOMERS"]}]}
                                                    :display       :table
                                                    :entity_id     "0123456789abcdef_0123"
                                                    :type          :question
                                                    :card_schema   24
                                                    :name          "Some card"
                                                    :table_id      ["bad-db" nil "CUSTOMERS"]
                                                    :visualization_settings {}}])
                _         (serdes.load/load-metabase! ingestion)
                stub      (t2/select-one :model/Database :name "bad-db")]
            (is (=? {:engine  :postgres
                     :details {}
                     :is_stub true}
                    stub))
            (testing "the stub's table is synthesized as inactive"
              (is (=? {:active false}
                      (t2/select-one :model/Table :db_id (:id stub) :name "CUSTOMERS"))))
            (is (= (:id stub)
                   (t2/select-one-fn :database_id :model/Card :entity_id "0123456789abcdef_0123")))))
        (testing "depending on nonexisting values fails"
          (let [ingestion (ts/ingestion-in-memory [{:serdes/meta   [{:model "Card" :id "0123456789abcdef_0124"}]
                                                    :collection_id "missingcollection0001"
                                                    :created_at    (t/instant)
                                                    :creator_id    "glee@rush.yyz"
                                                    :database_id   "my-db"
                                                    :dataset_query {:lib/type :mbql/query :database "my-db" :stages [{:lib/type :mbql.stage/mbql :source-table ["my-db" nil "CUSTOMERS"]}]}
                                                    :display       :table
                                                    :entity_id     "0123456789abcdef_0124"
                                                    :name          "Other card"
                                                    :table_id      ["my-db" nil "CUSTOMERS"]
                                                    :visualization_settings {}}])
                e         (try
                            (serdes.load/load-metabase! ingestion)
                            nil
                            (catch clojure.lang.ExceptionInfo e e))]
            (is (serialization/load-error? e))
            (testing "load error names entity holding dangling reference (GHY-3992)"
              (is (=? {:model :model/Card :id "0123456789abcdef_0124" :name "Other card"}
                      (ex-data e))))
            (testing "cause chain names missing target"
              (is (=? {:model :model/Collection :id "missingcollection0001"}
                      (some #(when (serialization/target-not-found? %) (ex-data %))
                            (take-while some? (iterate ex-cause e))))))))
        (testing "a result_metadata table_id naming an absent database creates a stub database"
          (let [ingestion (ts/ingestion-in-memory [{:serdes/meta     [{:model "Card" :id "0123456789abcdef_0125"}]
                                                    :created_at      (t/instant)
                                                    :creator_id      "glee@rush.yyz"
                                                    :database_id     "my-db"
                                                    :dataset_query   {:database "my-db"
                                                                      :type     :query
                                                                      :query    {:source-table ["my-db" nil "CUSTOMERS"]}}
                                                    :display         :table
                                                    :entity_id       "0123456789abcdef_0125"
                                                    :name            "Some card"
                                                    :result_metadata [{:name      "STATE"
                                                                       :base_type :type/Text
                                                                       :table_id  ["absent-db" nil "CUSTOMERS"]}]
                                                    :table_id        ["my-db" nil "CUSTOMERS"]
                                                    :visualization_settings {}}])]
            (serdes.load/load-metabase! ingestion)
            (is (true? (t2/select-one-fn :is_stub :model/Database :name "absent-db")))))))))

(deftest import-card-on-missing-database-remaps-viz-settings-fields-test
  (mt/with-empty-h2-app-db!
    (ts/create! :model/User :first_name "Test" :last_name "User" :email "user@example.com")
    (let [eid       "0123456789abcdef_0123"
          field-ref ["bad-db" nil "CUSTOMERS" "STATE"]]
      (serdes.load/load-metabase!
       (ts/ingestion-in-memory
        [{:serdes/meta   [{:model "Card" :id eid}]
          :created_at    (t/instant)
          :creator_id    "user@example.com"
          :dataset_query {:lib/type :mbql/query :database "bad-db"
                          :stages [{:lib/type :mbql.stage/mbql :source-table ["bad-db" nil "CUSTOMERS"]}]}
          :display       :table
          :entity_id     eid
          :type          :question
          :card_schema   24
          :name          "Some card"
          :visualization_settings
          {:table.columns   [{:name "STATE" :fieldRef ["field" field-ref nil] :enabled true}]
           :column_settings {(json/encode ["ref" ["field" field-ref nil]]) {:column_title "State"}}}}]))
      (let [stub-db  (t2/select-one :model/Database :name "bad-db")
            table    (t2/select-one :model/Table :db_id (:id stub-db) :name "CUSTOMERS")
            field-id (t2/select-one-fn :id :model/Field :table_id (:id table) :name "STATE")
            settings (t2/select-one-fn :visualization_settings :model/Card :entity_id eid)]
        (testing "column order refers to the stub database field"
          (is (=? [{:name "STATE" :fieldRef [:field field-id nil]}]
                  (:table.columns settings))))
        (testing "column settings key refers to the stub database field"
          (is (= {(json/encode ["ref" ["field" field-id nil]]) {:column_title "State"}}
                 (:column_settings settings))))))))

(deftest card-with-snippet-test
  (let [db1s      (atom nil)
        table1s   (atom nil)
        snippet1s (atom nil)
        card1s    (atom nil)
        extracted (atom nil)]
    (testing "snippets referenced by native cards must be deserialized"
      (mt/with-empty-h2-app-db!
        (reset! db1s      (ts/create! :model/Database :name "my-db"))
        (reset! table1s   (ts/create! :model/Table :name "CUSTOMERS" :db_id (:id @db1s)))
        (reset! snippet1s (ts/create! :model/NativeQuerySnippet :name "some snippet"))
        (reset! card1s    (ts/create! :model/Card
                                      :name "the query"
                                      :dataset_query {:database (:id @db1s)
                                                      :type     :native
                                                      :native   {:template-tags {"snippet: things"
                                                                                 {:id           "e2d15f07-37b3-01fc-3944-2ff860a5eb46"
                                                                                  :name         "snippet: filtered data"
                                                                                  :display-name "Snippet: Filtered Data"
                                                                                  :type         :snippet
                                                                                  :snippet-name "filtered data"
                                                                                  :snippet-id   (:id @snippet1s)}}
                                                                 :query         "SELECT 1;"}}))
        (ts/create! :model/User :first_name "Geddy" :last_name "Lee" :email "glee@rush.yyz")
        (testing "on extraction"
          (reset! extracted (ts/extract-one "Card" (:id @card1s)))
          (is (=? {:stages [{:lib/type      :mbql.stage/native
                             :template-tags [{:name "snippet: things", :snippet-id (:entity_id @snippet1s)}]}]}
                  (:dataset_query @extracted))))
        (testing "when loading"
          (let [new-eid   (u/generate-nano-id)
                ingestion (ts/ingestion-in-memory [(assoc @extracted :entity_id new-eid)])]
            (is (some? (serdes.load/load-metabase! ingestion)))
            (is (= (:id @snippet1s)
                   (-> (t2/select-one :model/Card :entity_id new-eid)
                       :dataset_query
                       lib/all-template-tags-map
                       (get "snippet: things")
                       :snippet-id)))))))))

(deftest snippet-with-unique-name
  (testing "Snippets with the same name should be replaced/removed on deserialization"
    (mt/with-empty-h2-app-db!
      (let [unique-name "some snippet"
            snippet     (ts/create! :model/NativeQuerySnippet :name unique-name)
            id1         (u/generate-nano-id)
            id2         (u/generate-nano-id)
            load!       #(serdes.load/load-metabase!
                          (ts/ingestion-in-memory (into [] (serialization/export :model/NativeQuerySnippet [%]))))]
        (testing "setup is correct"
          (is (= (:entity_id snippet)
                 (t2/select-one-fn :entity_id :model/NativeQuerySnippet :name unique-name))))
        (testing "loading snippet with same name will get it renamed"
          (load! (assoc snippet :entity_id id1))
          (testing "old snippet is in place"
            (is (= (:entity_id snippet)
                   (t2/select-one-fn :entity_id :model/NativeQuerySnippet :name unique-name))))
          (testing "new one got new name"
            (is (= (str unique-name " (copy)")
                   (t2/select-one-fn :name :model/NativeQuerySnippet :entity_id id1)))))
        (testing "can handle multiple name conflicts"
          (load! (assoc snippet :entity_id id2))
          (is (= (str unique-name " (copy) (copy)")
                 (t2/select-one-fn :name :model/NativeQuerySnippet :entity_id id2))))
        (testing "will still update original one"
          (load! (assoc snippet :content "11 = 11"))
          (is (=? {:name unique-name
                   :content "11 = 11"}
                  (t2/select-one :model/NativeQuerySnippet :entity_id (:entity_id snippet)))))))))

(deftest snippet-referencing-snippet-round-trip-test
  (testing "A snippet tag referencing another snippet exports its entity_id and imports the local id"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [a (ts/create! :model/NativeQuerySnippet :name "A" :content "1 = 1")
                b (ts/create! :model/NativeQuerySnippet :name "B" :content "{{snippet: A}} AND 2 = 2")]
            (reset! serialized [(ts/extract-one "NativeQuerySnippet" (:id b))
                                (ts/extract-one "NativeQuerySnippet" (:id a))])
            (is (=? {"snippet: A" {:snippet-id (:entity_id a)}}
                    (:template_tags (first @serialized))))))
        (ts/with-db dest-db
          (ts/create! :model/NativeQuerySnippet :name "Unrelated" :content "3 = 3")
          (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
          (is (=? {"snippet: A" {:snippet-id (t2/select-one-pk :model/NativeQuerySnippet :name "A")}}
                  (t2/select-one-fn :template_tags :model/NativeQuerySnippet :name "B"))))))))

(deftest snippet-template-tags-import-test
  (testing "Template tags import preserves nil, empty, and populated values"
    (testing "Missing template_tags field -> {} when selected"
      (mt/with-empty-h2-app-db!
        (let [snippet-data {:serdes/meta [{:model "NativeQuerySnippet"
                                           :id    "test-entity-1"
                                           :label "test_snippet_1"}]
                            :name        "no-tags-field"
                            :content     "WHERE id = {{id}}"
                            :creator_id  "test@example.com"
                            :entity_id   "test-entity-1"}
              ingestion    (ts/ingestion-in-memory [snippet-data])]
          (serdes.load/load-metabase! ingestion)
          (let [template-tags (t2/select-one-fn :template_tags :model/NativeQuerySnippet :entity_id "test-entity-1")]
            ;; Toucan hooks compute the template-tags:
            (is (=? {"id" {:type         :text
                           :display-name "ID"
                           :name         "id"}}
                    template-tags))))))
    (testing "Empty map template_tags -> preserved as empty map"
      (mt/with-empty-h2-app-db!
        (let [snippet-data {:serdes/meta   [{:model "NativeQuerySnippet"
                                             :id    "test-entity-2"
                                             :label "test_snippet_2"}]
                            :name          "empty-tags"
                            :content       "SELECT 1"
                            :template_tags {}
                            :creator_id    "test@example.com"
                            :entity_id     "test-entity-2"}
              ingestion    (ts/ingestion-in-memory [snippet-data])]
          (serdes.load/load-metabase! ingestion)
          (let [template-tags (t2/select-one-fn :template_tags :model/NativeQuerySnippet :entity_id "test-entity-2")]
            (is (= {} template-tags))))))
    (testing "Snippet template tags get preserved rather than recalculated"
      (mt/with-empty-h2-app-db!
        (let [snippet-data {:serdes/meta   [{:model "NativeQuerySnippet"
                                             :id    "test-entity-3"
                                             :label "test_snippet_3"}]
                            :name          "with-tags"
                            :content       "WHERE id = {{snippet: id}}"
                            :template_tags {"id" {:type         :snippet
                                                  :name         "snippet: id"
                                                  :snippet-name "id"
                                                  ;; Definitely not calculated that way:
                                                  :display-name "Snippet: WOOP"}}
                            :creator_id    "test@example.com"
                            :entity_id     "test-entity-3"}
              ingestion    (ts/ingestion-in-memory [snippet-data])]
          (serdes.load/load-metabase! ingestion)
          (let [template-tags (t2/select-one-fn :template_tags :model/NativeQuerySnippet :entity_id "test-entity-3")]
            (is (=? {"snippet: id" {:type         :snippet
                                    :name         "snippet: id"
                                    :display-name "Snippet: WOOP"}}
                    template-tags))))))))

(deftest load-native-card-template-tags-remap-test
  (testing "card template tag names, display names, and the native text follow :card-id to the local card id (#77516)"
    (let [serialized (atom nil)
          target1s   (atom nil)
          target-eid (atom nil)
          native-eid (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db       (ts/create! :model/Database :name "tag-db")
                table    (ts/create! :model/Table :name "customers" :db_id (:id db))
                user     (ts/create! :model/User :first_name "Tag" :last_name "User" :email "tag@user.example")
                coll     (ts/create! :model/Collection :name "Tag Collection")
                target   (ts/create! :model/Card
                                     :name "BH Population Model"
                                     :collection_id (:id coll)
                                     :creator_id (:id user)
                                     :database_id (:id db)
                                     :table_id (:id table)
                                     :dataset_query {:type     :query
                                                     :database (:id db)
                                                     :query    {:source-table (:id table)}})
                tag-name (str "#" (:id target) "-bh-population-model")]
            (ts/create! :model/Card
                        :name "Native Referencing Card"
                        :collection_id (:id coll)
                        :creator_id (:id user)
                        :database_id (:id db)
                        :query_type :native
                        :entity_id "nativecardtagseid0001"
                        :dataset_query {:type     :native
                                        :database (:id db)
                                        :native   {:query (format "SELECT * FROM {{%s}}" tag-name)
                                                   :template-tags
                                                   {tag-name {:id           "203a5ecb-24b1-4d5b-8bee-b3520d21fa89"
                                                              :name         tag-name
                                                              :display-name (u.humanization/name->human-readable-name :simple tag-name)
                                                              :type         "card"
                                                              :card-id      (:id target)}}}})
            (reset! target1s target)
            (reset! target-eid (:entity_id target))
            (reset! native-eid "nativecardtagseid0001")
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true :no-settings true})))
            (testing "the export names the referenced card by its entity_id, not its local id"
              (let [exported-name (str "#" (:entity_id target) "-bh-population-model")]
                (is (=? {:dataset_query {:stages [{:native        (format "SELECT * FROM {{%s}}" exported-name)
                                                   :template-tags [{:name         exported-name
                                                                    :display-name (u.humanization/name->human-readable-name
                                                                                   :simple exported-name)}]}]}}
                        (m/find-first #(= "nativecardtagseid0001" (:entity_id %)) @serialized)))))))
        (ts/with-db dest-db
          ;; pre-create some cards so the referenced card can't land on its source id
          (let [db    (ts/create! :model/Database :name "other-db")
                table (ts/create! :model/Table :name "orders" :db_id (:id db))
                user  (ts/create! :model/User :first_name "Tag" :last_name "User" :email "tag@user.example")]
            (dotimes [i 3]
              (ts/create! :model/Card
                          :name (str "Filler " i)
                          :creator_id (:id user)
                          :database_id (:id db)
                          :table_id (:id table)
                          :dataset_query {:type     :query
                                          :database (:id db)
                                          :query    {:source-table (:id table)}})))
          (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
          (let [target-id    (t2/select-one-fn :id :model/Card :entity_id @target-eid)
                new-tag-name (str "#" target-id "-bh-population-model")
                stored-query #(t2/select-one-fn :dataset_query :model/Card :entity_id @native-eid)
                query        (stored-query)]
            (is (some? target-id))
            (is (not= (:id @target1s) target-id)
                "the referenced card must land on a different id for this test to prove anything")
            (is (= (format "SELECT * FROM {{%s}}" new-tag-name)
                   (-> query :stages first :native)))
            (is (=? [{:type         :card
                      :name         new-tag-name
                      :display-name (u.humanization/name->human-readable-name :simple new-tag-name)
                      :card-id      target-id}]
                    (-> query :stages first :template-tags)))
            (testing "re-importing over the existing card (the update path) repairs the same way"
              (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
              (is (= query (stored-query))))
            (testing "an export that names the referenced card by its source id loads the same way"
              (let [tag-name     #(str "#" % "-bh-population-model")
                    display-name #(u.humanization/name->human-readable-name :simple (tag-name %))
                    source-id    (:id @target1s)]
                (serdes.load/load-metabase!
                 (ts/ingestion-in-memory
                  (match/replace-all @serialized
                    #{(display-name @target-eid)} (display-name source-id)
                    #'string? (str/replace &match (tag-name @target-eid) (tag-name source-id))))))
              (is (= query (stored-query))))
            (testing "an export whose tag name names another card's entity_id is repaired from :card-id"
              (let [tag-name     #(str "#" % "-bh-population-model")
                    display-name #(u.humanization/name->human-readable-name :simple (tag-name %))
                    other-eid    "otherCardEntityId0001"]
                (serdes.load/load-metabase!
                 (ts/ingestion-in-memory
                  (match/replace-all @serialized
                    #{(display-name @target-eid)} (display-name other-eid)
                    #'string? (str/replace &match (tag-name @target-eid) (tag-name other-eid))))))
              (is (= query (stored-query))))))))))

(deftest load-database-with-user-scheduled-syncs-test
  (testing "a Database file from an older export whose details let the user schedule syncs keeps its schedules"
    (mt/with-empty-h2-app-db!
      (let [db   (ts/create! :model/Database :name "scheduled-db" :engine :postgres)
            file (assoc (ts/extract-one "Database" (:id db))
                        :details                     {:let-user-control-scheduling true}
                        :metadata_sync_schedule      "0 10 * * * ? *"
                        :cache_field_values_schedule "0 0 16 * * ? *")]
        (t2/delete! :model/Database :id (:id db))
        (serdes.load/load-metabase! (ts/ingestion-in-memory [file]))
        (is (=? {:metadata_sync_schedule      "0 10 * * * ? *"
                 :cache_field_values_schedule "0 0 16 * * ? *"}
                (t2/select-one :model/Database :name "scheduled-db")))))))

(deftest load-action-test
  (let [serialized (atom nil)
        eid (u/generate-nano-id)]
    (ts/with-dbs [source-db dest-db]
      (testing "extraction succeeds"
        (ts/with-db source-db
          (let [db       (ts/create! :model/Database :name "my-db")
                card     (ts/create! :model/Card
                                     :name "the query"
                                     :query_type :native
                                     :type :model
                                     :database_id (:id db)
                                     :dataset_query {:database (:id db)
                                                     :type   :native
                                                     :native {:query "select 1"}})
                _action-id (:id (first (action/create-actions! [(lib/normalize ::actions.schema/action.for-insert
                                                                               {:entity_id     eid
                                                                                :name          "the action"
                                                                                :model_id      (:id card)
                                                                                :type          :query
                                                                                :dataset_query (mt/native-query {:query "SELECT * FROM users LIMIT 1"})
                                                                                :database_id   (:id db)})])))]
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true :no-settings true})))
            (let [action-serialized (first (filter (fn [entity] (= [:model/Action eid] (serialization/key-of entity)))
                                                   @serialized))]
              (is (some? action-serialized))
              (testing ":type is the keyword the Action stores, which the YAML writes as its name"
                (is (= :query (:type action-serialized))))))))
      (testing "loading succeeds"
        (ts/with-db dest-db
          (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
          (let [action (action/select-action :entity_id eid)]
            (is (some? action))
            (is (some? (:dataset_query action)))
            (testing ":type should be a keyword again"
              (is (keyword? (:type action))))))))))

(deftest remove-dashcards-test
  (let [serialized (atom nil)
        dash1s     (atom nil)
        dash1d     (atom nil)
        dashcard1s (atom nil)
        dashcard2d (atom nil)
        tab1s      (atom nil)
        tab2d      (atom nil)]
    (ts/with-dbs [source-db dest-db]
      (testing "Serializing the original database"
        (ts/with-db source-db
          (reset! dash1s (ts/create! :model/Dashboard :name "My Dashboard"))
          (reset! tab1s (ts/create! :model/DashboardTab :name "Tab 1" :dashboard_id (:id @dash1s)))
          (reset! dashcard1s (ts/create! :model/DashboardCard :dashboard_id (:id @dash1s) :dashboard_tab_id (:id tab1s)))
          (reset! serialized (into [] (serdes.extract/extract {:include-h2? true :no-settings true})))))
      (testing "New dashcard will be removed on load"
        (ts/with-db dest-db
          (reset! dash1d (ts/create! :model/Dashboard :name "Weird Name" :entity_id (:entity_id @dash1s)))
          ;; A dashcard to be removed since it does not exist in serialized data
          (reset! dashcard2d (ts/create! :model/DashboardCard :dashboard_id (:id @dash1d)))
          (reset! tab2d (ts/create! :model/DashboardTab :name "Tab 2" :dashboard_id (:id @dash1d)))
          ;; Load the serialized content.
          (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
          (reset! dash1d (-> (t2/select-one :model/Dashboard :name "My Dashboard")
                             (t2/hydrate :dashcards)
                             (t2/hydrate :tabs)))
          (testing "Dashboard has correct number of dashcards"
            (is (= 1
                   (count (:dashcards @dash1d))))
            (is (= (:entity_id @dashcard1s)
                   (get-in @dash1d [:dashcards 0 :entity_id])))
            (is (not= (:entity_id @dashcard1s)
                      (:entity_id @dashcard2d))))
          (testing "Dashboard has correct number of tabs"
            (is (= 1
                   (count (:tabs @dash1d))))
            (is (= (:entity_id @tab1s)
                   (get-in @dash1d [:tabs 0 :entity_id])))
            (is (not= (:entity_id @tab1s)
                      (:entity_id @tab2d)))))))))

(deftest dashcard-series-test
  (ts/with-dbs [source-db dest-db]
    (testing "Dashcard series are updated and deleted correctly"
      (ts/with-db source-db
        (let [dash1s        (ts/create! :model/Dashboard :name "My Dashboard")
              tab1s         (ts/create! :model/DashboardTab :name "Tab 1" :dashboard_id (:id dash1s))
              card1s        (ts/create! :model/Card :name "The Card")
              series-card1s (ts/create! :model/Card :name "The Series Card 1")
              series-card2s (ts/create! :model/Card :name "The Series Card 2")
              series-card3s (ts/create! :model/Card :name "The Series Card 3")
              dashcard1s    (ts/create! :model/DashboardCard :card_id (:id card1s) :dashboard_id (:id dash1s) :dashboard_tab_id (:id tab1s))
              series1s      (ts/create! :model/DashboardCardSeries :dashboardcard_id (:id dashcard1s) :card_id (:id series-card1s) :position 0)
              series2s      (ts/create! :model/DashboardCardSeries :dashboardcard_id (:id dashcard1s) :card_id (:id series-card2s) :position 1)
              series3s      (ts/create! :model/DashboardCardSeries :dashboardcard_id (:id dashcard1s) :card_id (:id series-card3s) :position 2)
              extract1      (into [] (serdes.extract/extract {:include-h2? true :no-settings true}))]
          (ts/with-db dest-db
            (serdes.load/load-metabase! (ts/ingestion-in-memory extract1))
            (ts/with-db source-db
              ;; delete the 1st series and update the 3rd series to have position 0, and the 2nd series to have position 1
              (t2/delete! :model/DashboardCardSeries :id (:id series1s))
              (t2/update! :model/DashboardCardSeries :id (:id series3s) {:position 0})
              (t2/update! :model/DashboardCardSeries :id (:id series2s) {:position 1})
              (let [extract2 (into [] (serdes.extract/extract {:include-h2? true :no-settings true :no-data-model true}))]
                (ts/with-db dest-db
                  (let [series-card2d        (t2/select-one :model/Card :entity_id (:entity_id series-card2s))
                        series-card3d        (t2/select-one :model/Card :entity_id (:entity_id series-card3s))
                        ;; we deleted the card that corresponds to `series1s`, so a shortcut is to get the one with position=0
                        series-to-be-deleted (t2/select-one :model/DashboardCardSeries :position 0)]
                    (testing "Sense check: there are 3 series for the dashboard card initially"
                      (is (= 3
                             (t2/count :model/DashboardCardSeries :dashboardcard_id (:dashboardcard_id series-to-be-deleted)))))
                    (serdes.load/load-metabase! (ts/ingestion-in-memory extract2))
                    (let [dash1d (-> (t2/select-one :model/Dashboard :name "My Dashboard")
                                     (t2/hydrate [:dashcards :series]))]
                      (testing "Dashboard cards have the same entity ID"
                        (is (= (:entity_id dashcard1s)
                               (get-in dash1d [:dashcards 0 :entity_id]))))
                      (testing "The dashboard's series is updated"
                        (is (=? [{:id (:id series-card3d)}
                                 {:id (:id series-card2d)}]
                                (get-in dash1d [:dashcards 0 :series]))))
                      (testing "Dashboard card series are correctly updated/deleted in the database"
                        (is (=? [{:position 0
                                  :card_id  (:id series-card3d)}
                                 {:position 1
                                  :card_id  (:id series-card2d)}]
                                (->> (t2/select :model/DashboardCardSeries :dashboardcard_id (:dashboardcard_id series-to-be-deleted))
                                     (sort-by :position))))))))))))))))

(deftest dashcard-series-multi-test
  (ts/with-dbs [source-db dest-db]
    (testing "Dashcard series works correctly with one card in multiple series"
      (ts/with-db source-db
        (mt/with-temp [:model/Dashboard           dash {:name "Dashboard"}
                       :model/Card                c1   {:name "Card 1"}
                       :model/Card                c2   {:name "Card 2"}
                       :model/Card                sc   {:name "Series Card"}
                       :model/DashboardCard       dc1  {:card_id (:id c1) :dashboard_id (:id dash)}
                       :model/DashboardCard       dc2  {:card_id (:id c2) :dashboard_id (:id dash)}
                       :model/DashboardCardSeries _s1  {:dashboardcard_id (:id dc1) :card_id (:id sc) :position 0}
                       :model/DashboardCardSeries _s2  {:dashboardcard_id (:id dc2) :card_id (:id sc) :position 0}]
          (let [extract (into [] (serdes.extract/extract {:include-h2? true :no-settings true}))]
            (ts/with-db dest-db
              (serdes.load/load-metabase! (ts/ingestion-in-memory extract))
              (testing "Both series get imported even though they point at the same card"
                (is (= 2
                       (t2/count :model/DashboardCardSeries)))))))))))

(deftest extraneous-keys-test
  (let [serialized (atom nil)
        eid (u/generate-nano-id)]
    (ts/with-dbs [source-db dest-db]
      (testing "Sprinkle the source database with a variety of different models"
        (ts/with-db source-db
          (let [db         (ts/create! :model/Database :name "my-db")
                card       (ts/create! :model/Card
                                       :name "the query"
                                       :query_type :native
                                       :type :model
                                       :database_id (:id db)
                                       :dataset_query {:database (:id db)
                                                       :type     :native
                                                       :native   {:query "wow"}})
                parent     (ts/create! :model/Collection :name "Parent Collection" :location "/")
                _child     (ts/create! :model/Collection
                                       :name "Child Collection"
                                       :location (format "/%d/" (:id parent)))
                _action-id (:id (first (action/create-actions! [{:entity_id     eid
                                                                 :name          "the action"
                                                                 :model_id      (:id card)
                                                                 :type          :query
                                                                 :dataset_query (lib/native-query
                                                                                 (lib-be/application-database-metadata-provider (:id db))
                                                                                 "SELECT 1")
                                                                 :database_id   (:id db)}])))]
            (reset! serialized
                    (->> (serdes.extract/extract {:include-h2? true})
                         ;; add an extra key to *every serialized model*
                         (map #(assoc % :my-extraneous-keeeeeey "foobar!!!!"))
                         (into []))))))
      (testing "The extraneous keys do not interfere with loading"
        (ts/with-db dest-db
          (is (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))))))))

(deftest circular-links-test
  (ts/with-dbs [source-db dest-db]
    (ts/with-db source-db
      (let [coll          (ts/create! :model/Collection :name "coll")
            card          (ts/create! :model/Card :name "card" :collection_id (:id coll))
            dash1         (ts/create! :model/Dashboard :name "dash1" :collection_id (:id coll))
            dash2         (ts/create! :model/Dashboard :name "dash2" :collection_id (:id coll))
            dash3         (ts/create! :model/Dashboard :name "dash3" :collection_id (:id coll))
            dc1           (ts/create! :model/DashboardCard :dashboard_id (:id dash1) :card_id (:id card)
                                      :visualization_settings {:click_behavior {:type     "link"
                                                                                :linkType "dashboard"
                                                                                :targetId (:id dash2)}})
            dc2           (ts/create! :model/DashboardCard :dashboard_id (:id dash2) :card_id (:id card)
                                      :visualization_settings {:click_behavior {:type     "link"
                                                                                :linkType "dashboard"
                                                                                :targetId (:id dash3)}})
            dc3           (ts/create! :model/DashboardCard :dashboard_id (:id dash2) :card_id (:id card)
                                      :visualization_settings {:click_behavior {:type     "link"
                                                                                :linkType "dashboard"
                                                                                :targetId (:id dash1)}})
            card-2        (ts/create! :model/Card :name "card-2" :dashboard_id (:id dash1))
            _dc2-1        (ts/create! :model/DashboardCard :dashboard_id (:id dash1) :card_id (:id card-2))
            ser           (into [] (serdes.extract/extract {:include-h2? true :no-settings   true
                                                            :no-data-model false}))
            select-target #(-> % :visualization_settings :click_behavior :targetId)]
        ;; loaded to the same db so we know ids won't be corrupted
        (testing "Dashcard ids won't be changed by loading on top of them"
          (is (serdes.load/load-metabase! (ts/ingestion-in-memory ser)))
          (is (= (:id dc1)
                 (t2/select-one-fn :id :model/DashboardCard :entity_id (:entity_id dc1))))
          (is (= (:id dc2)
                 (t2/select-one-fn :id :model/DashboardCard :entity_id (:entity_id dc2))))
          (is (= (:id dc3)
                 (t2/select-one-fn :id :model/DashboardCard :entity_id (:entity_id dc3))))
          (is (= (:id dash2)
                 (t2/select-one-fn select-target :model/DashboardCard :entity_id (:entity_id dc1))))
          (is (= (:id dash3)
                 (t2/select-one-fn select-target :model/DashboardCard :entity_id (:entity_id dc2))))
          (is (= (:id dash1)
                 (t2/select-one-fn select-target :model/DashboardCard :entity_id (:entity_id dc3)))))
        ;; loaded to a different db so we know it works for sure instead of relying on data being present in the
        ;; database
        (ts/with-db dest-db
          (is (serdes.load/load-metabase! (ts/ingestion-in-memory ser)))
          (testing "Circular dependencies work for Dashboard Questions as well"
            (is (= (t2/select-one-fn :id :model/Dashboard :entity_id (:entity_id dash1))
                   (t2/select-one-fn :dashboard_id :model/Card :entity_id (:entity_id card-2))))))))))

(defn- card-sourced-param
  "A category parameter whose dropdown values come from `card-id`'s results."
  [card-id]
  {:id                   "abc"
   :type                 "category"
   :name                 "CATEGORY"
   :slug                 "category"
   :values_source_type   "card"
   :values_source_config {:card_id card-id}})

(deftest self-referencing-parameter-card-test
  (testing "a card whose parameter sources dropdown values from the card itself can be loaded (#73133)"
    (ts/with-dbs [source-db dest-db]
      (ts/with-db source-db
        (let [coll (ts/create! :model/Collection :name "coll")
              card (ts/create! :model/Card :name "self-ref card" :collection_id (:id coll))
              _    (t2/update! :model/Card :id (:id card)
                               {:parameters [(card-sourced-param (:id card))]})
              ser  (into [] (serdes.extract/extract {:include-h2? true :no-settings   true
                                                     :no-data-model false}))]
          (testing "loading on top of the existing card"
            (is (serdes.load/load-metabase! (ts/ingestion-in-memory ser)))
            (is (= (:id card)
                   (-> (t2/select-one :model/Card :entity_id (:entity_id card))
                       :parameters first :values_source_config :card_id))))
          (testing "loading into an empty database"
            (ts/with-db dest-db
              (is (serdes.load/load-metabase! (ts/ingestion-in-memory ser)))
              (let [new-card (t2/select-one :model/Card :entity_id (:entity_id card))]
                (is (= (:id new-card)
                       (-> new-card :parameters first :values_source_config :card_id)))))))))))

(deftest mutually-referencing-parameter-cards-test
  (testing "two cards whose parameters source dropdown values from each other can be loaded (#73133)"
    (ts/with-dbs [source-db dest-db]
      (ts/with-db source-db
        (let [coll   (ts/create! :model/Collection :name "coll")
              card-a (ts/create! :model/Card :name "card a" :collection_id (:id coll))
              card-b (ts/create! :model/Card :name "card b" :collection_id (:id coll))
              _      (t2/update! :model/Card :id (:id card-a) {:parameters [(card-sourced-param (:id card-b))]})
              _      (t2/update! :model/Card :id (:id card-b) {:parameters [(card-sourced-param (:id card-a))]})
              ser    (into [] (serdes.extract/extract {:include-h2? true :no-settings   true
                                                       :no-data-model false}))]
          (testing "loading on top of the existing cards"
            (is (serdes.load/load-metabase! (ts/ingestion-in-memory ser)))
            (is (= (:id card-b)
                   (-> (t2/select-one :model/Card :entity_id (:entity_id card-a))
                       :parameters first :values_source_config :card_id)))
            (is (= (:id card-a)
                   (-> (t2/select-one :model/Card :entity_id (:entity_id card-b))
                       :parameters first :values_source_config :card_id))))
          (testing "loading into an empty database"
            (ts/with-db dest-db
              (is (serdes.load/load-metabase! (ts/ingestion-in-memory ser)))
              (let [new-a (t2/select-one :model/Card :entity_id (:entity_id card-a))
                    new-b (t2/select-one :model/Card :entity_id (:entity_id card-b))]
                (is (= (:id new-b)
                       (-> new-a :parameters first :values_source_config :card_id)))
                (is (= (:id new-a)
                       (-> new-b :parameters first :values_source_config :card_id)))))))))))

(deftest dashboard-parameter-sourcing-own-dashboard-question-test
  (testing "a dashboard whose parameter sources dropdown values from a dashboard question on that same dashboard can be loaded (#73133)"
    (ts/with-dbs [source-db dest-db]
      (ts/with-db source-db
        (let [coll (ts/create! :model/Collection :name "coll")
              dash (ts/create! :model/Dashboard :name "dash" :collection_id (:id coll))
              card (ts/create! :model/Card :name "dq card" :dashboard_id (:id dash))
              _    (ts/create! :model/DashboardCard :dashboard_id (:id dash) :card_id (:id card))
              _    (t2/update! :model/Dashboard :id (:id dash)
                               {:parameters [(card-sourced-param (:id card))]})
              ser  (into [] (serdes.extract/extract {:include-h2? true :no-settings   true
                                                     :no-data-model false}))]
          (testing "loading on top of the existing dashboard"
            (is (serdes.load/load-metabase! (ts/ingestion-in-memory ser)))
            (is (= (:id card)
                   (-> (t2/select-one :model/Dashboard :entity_id (:entity_id dash))
                       :parameters first :values_source_config :card_id))))
          (testing "loading into an empty database"
            (ts/with-db dest-db
              (is (serdes.load/load-metabase! (ts/ingestion-in-memory ser)))
              (let [new-dash (t2/select-one :model/Dashboard :entity_id (:entity_id dash))
                    new-card (t2/select-one :model/Card :entity_id (:entity_id card))]
                (is (= (:id new-card)
                       (-> new-dash :parameters first :values_source_config :card_id)))
                (is (= (:id new-dash)
                       (:dashboard_id new-card)))))))))))

(deftest continue-on-error-test
  (let [change-ser   (fn [ser changes] ;; kind of like left-join, but right side is indexed
                       (vec (for [entity ser]
                              (merge entity (get changes (:entity_id entity))))))
        logs-extract (fn [re logs]
                       (keep #(not-empty (rest (re-find re %)))
                             (map :message logs)))]
    (mt/with-empty-h2-app-db!
      (mt/with-temp [:model/Collection coll {:name "coll"}
                     :model/Card       c1   {:name "card1" :collection_id (:id coll)}
                     :model/Card       c2   {:name "card2" :collection_id (:id coll)}
                     :model/Card       _c3  {:name "card3" :collection_id (:id coll)}]
        (testing "It's possible to skip a few errors during extract"
          (let [validate-export (mt/original-fn #'serialization.entity/validate-export)
                skip-c1         (fn [model entity]
                                  (if (= (:entity_id entity) (:entity_id c1))
                                    (throw (ex-info "Skip me" {}))
                                    (validate-export model entity)))]
            (mt/with-dynamic-fn-redefs [serialization.entity/validate-export skip-c1]
              (mt/with-log-messages-for-level [messages [metabase.serialization :warn]]
                (let [ser (vec (serdes.extract/extract {:no-settings       true
                                                        :no-data-model     true
                                                        :no-transforms     true
                                                        :continue-on-error true}))]
                  (is (= 3 (count ser)))
                  (is (not-any? #(= (:entity_id c1) (:entity_id %)) ser)))
                (is (= [["Card" (str (:id c1))]]
                       (logs-extract #"Skipping Error extracting (\w+) (\d+)"
                                     (messages))))))))
        (testing "It's possible to skip a few errors during load"
          (let [ser     (vec (serdes.extract/extract {:include-h2? true :no-settings   true
                                                      :no-data-model true
                                                      :no-transforms true}))
                changed (change-ser ser {(:entity_id c2) {:collection_id "does-not-exist"}})]
            (mt/with-log-messages-for-level [messages [metabase-enterprise :warn]]
              (let [report (serdes.load/load-metabase! (ts/ingestion-in-memory changed) {:continue-on-error true})]
                (is (= 1 (count (:errors report))))
                (is (= 4 (count (:seen report)))))
              (let [log-msgs (logs-extract #"Skipping deserialization error: (.*)" (messages))]
                (is (= 1 (count log-msgs)))
                (is (str/includes? (ffirst log-msgs) "Failed to load Card"))))))))))

(deftest with-dbs-works-as-expected-test
  (ts/with-dbs [source-db dest-db]
    (ts/with-db source-db
      (mt/with-temp
        [:model/Card _ {:name "MY CARD"}]
        (testing "card is available in the source db"
          (is (some? (t2/select-one :model/Card :name "MY CARD"))))
        (ts/with-db dest-db
          (testing "card should not be available in the dest db"
            (is (nil? (t2/select-one :model/Card :name "MY CARD")))))))))

(deftest database-test
  (ts/with-dbs [source-db dest-db]
    (ts/with-db source-db
      (mt/with-temp [:model/Database   _ {:name    "My Database"
                                          :details {:some "secret"}}]
        (testing "without :include-database-secrets"
          (let [extracted (vec (serdes.extract/extract {:include-h2? true :no-settings true}))
                dbs       (filterv #(= "Database" (-> % :serdes/meta last :model)) extracted)]
            (is (= 1 (count dbs)))
            (is (not-any? :details dbs))
            (ts/with-db dest-db
              (testing "loading still works even if there are no details"
                (serdes.load/load-metabase! (ts/ingestion-in-memory extracted))
                (is (= {}
                       (t2/select-one-fn :details :model/Database)))
                (testing "If we did not export details - it won't override existing data"
                  (t2/update! :model/Database {:details {:other "secret"}})
                  (serdes.load/load-metabase! (ts/ingestion-in-memory extracted))
                  (is (= {:other "secret"}
                         (t2/select-one-fn :details :model/Database)))))))))
      (mt/with-temp [:model/Database   _ {:name    "My Database"
                                          :details {:some "secret"}}]
        (testing "connection details are never exported, even when :include-database-secrets is requested"
          (let [extracted (vec (serdes.extract/extract {:include-h2? true :no-settings true :include-database-secrets true}))
                dbs       (filterv #(= "Database" (-> % :serdes/meta last :model)) extracted)]
            (is (= 1 (count dbs)))
            (is (not-any? :details dbs))))))))

(deftest unique-dimensions-test
  (ts/with-dbs [source-db dest-db]
    (ts/with-db source-db
      (mt/with-temp [:model/Dimension d1 {:name     "Some Dimension"
                                          :field_id (mt/id :venues :price)
                                          :type     "internal"}]
        (let [ser (vec (serdes.extract/extract {:include-h2? true :no-settings true}))]
          (ts/with-db dest-db
            (mt/with-temp [:model/Dimension d2 {:name     "Absolutely Other Dimension"
                                                :field_id (mt/id :venues :price)
                                                :type     "internal"}]
              (serdes.load/load-metabase! (ts/ingestion-in-memory ser))
              (is (= (:entity_id d1)
                     (t2/select-one-fn :entity_id :model/Dimension :field_id (mt/id :venues :price))))
              (is (= nil
                     (t2/select-one :model/Dimension :entity_id (:entity_id d2)))))))))))

(deftest identically-named-fields-test
  (mt/with-empty-h2-app-db!
    (let [db (ts/create! :model/Database :name "mydb")
          t  (ts/create! :model/Table :name "table" :db_id (:id db))
          f1 (ts/create! :model/Field :name "field" :table_id (:id t))
          ;; name is the same, but parent_id is different
          f2 (ts/create! :model/Field :name "field" :table_id (:id t) :parent_id (:id f1))
          f3 (ts/create! :model/Field :name "field" :table_id (:id t) :parent_id (:id f2)
                         :description "desc")

          ser (into [] (serdes.extract/extract {:include-h2? true}))]
      (is (=? {:parent_id ["mydb" nil "table" "field"]}
              (ts/extract-one "Field" (:id f2))))
      (is (=? {:parent_id ["mydb" nil "table" "field" "field"]}
              (ts/extract-one "Field" (:id f3))))
      (t2/update! :model/Field :id (:id f3) {:description "some new one"})
      (is (serdes.load/load-metabase! (ts/ingestion-in-memory ser)))
      (is (= "desc"
             (t2/select-one-fn :description :model/Field :id (:id f3)))))))

(deftest field-data-sensitivity-round-trip-test
  (testing "data_sensitivity travels through export and import on both Field and FieldUserSettings"
    (let [serialized (atom nil)
          in-db?     (fn [entity] (-> entity serialization/key-of second first (= "labeled-db")))
          field-ser  (fn [entities field-name]
                       (u/seek #(and (in-db? %)
                                     (-> % :serdes/meta last :model (= "Field"))
                                     (= field-name (:name %)))
                               entities))]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db    (ts/create! :model/Database :name "labeled-db")
                table (ts/create! :model/Table    :name "CONTACTS" :db_id (:id db))
                email (ts/create! :model/Field    :name "CONTACT_EMAIL" :table_id (:id table) :data_sensitivity :PII)
                _     (ts/create! :model/Field    :name "CONTACT_ROW"   :table_id (:id table))
                _     (ts/create! :model/FieldUserSettings :field_id (:id email) :data_sensitivity :PII)]
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))
            (testing "the labeled Field and its FieldUserSettings both export the label"
              (is (= :PII (:data_sensitivity (field-ser @serialized "CONTACT_EMAIL"))))
              (is (= :PII (-> (u/seek #(and (in-db? %) (-> % :serdes/meta last :model (= "FieldUserSettings")))
                                      @serialized)
                              :data_sensitivity))))
            (testing "the unlabeled Field exports no data_sensitivity key"
              (is (not (contains? (field-ser @serialized "CONTACT_ROW") :data_sensitivity))))))
        (ts/with-db dest-db
          (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
          (let [db-id    (t2/select-one-fn :id :model/Database :name "labeled-db")
                table-id (t2/select-one-fn :id :model/Table :name "CONTACTS" :db_id db-id)
                email-id (t2/select-one-fn :id :model/Field :name "CONTACT_EMAIL" :table_id table-id)
                row-id   (t2/select-one-fn :id :model/Field :name "CONTACT_ROW"   :table_id table-id)]
            (testing "the label imports back to the keyword on the Field"
              (is (= :PII (t2/select-one-fn :data_sensitivity :model/Field :id email-id))))
            (testing "the label imports back to the keyword on the FieldUserSettings mirror"
              (is (= :PII (t2/select-one-fn :data_sensitivity :model/FieldUserSettings :field_id email-id))))
            (testing "the unlabeled field stays nil with no mirror row"
              (is (nil? (t2/select-one-fn :data_sensitivity :model/Field :id row-id)))
              (is (not (t2/exists? :model/FieldUserSettings :field_id row-id))))))))))

(deftest import-published-table-with-existing-database-test
  (testing "Importing a published table works when database already exists on target"
    (let [serialized (atom nil)
          coll-eid   (atom nil)]
      (ts/with-dbs [source-db dest-db]
        ;; Export from source (with no-data-model, so Database is not in export)
        (testing "export published table without database"
          (ts/with-db source-db
            (let [db   (ts/create! :model/Database :name "shared-db")
                  coll (ts/create! :model/Collection :name "My Collection")
                  table (ts/create! :model/Table
                                    :name "published_table"
                                    :db_id (:id db)
                                    :description "A published table")
                  _    (ts/create! :model/TableUserSettings
                                   :table_id (:id table)
                                   :is_published true
                                   :collection_id (:id coll))]
              (reset! coll-eid (:entity_id coll))
              (reset! serialized
                      (into [] (serdes.extract/extract
                                {:targets       [[:model/Collection (:id coll)]]
                                 :no-data-model true
                                 :no-settings   true}))))))
        (testing "serialized data contains table but not database"
          (is (some #(= "Table" (-> % :serdes/meta last :model)) @serialized))
          (is (not-any? #(= "Database" (-> % :serdes/meta last :model)) @serialized)))
        ;; Import to destination (where database already exists)
        (testing "import succeeds when database exists on target"
          (ts/with-db dest-db
            ;; Pre-create the database on target
            (let [target-db (ts/create! :model/Database :name "shared-db")]
              ;; Load the serialized content
              (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
              ;; Verify the table was imported correctly
              (let [imported-table (t2/select-one :model/Table :name "published_table")
                    imported-coll  (t2/select-one :model/Collection :entity_id @coll-eid)]
                (testing "table exists with correct properties"
                  (is (some? imported-table))
                  (is (= "A published table" (:description imported-table))))
                (testing "table is linked to correct database"
                  (is (= (:id target-db) (:db_id imported-table))))
                (testing "table is published in imported collection"
                  (is (=? {:is_published true :collection_id (:id imported-coll)}
                          (t2/select-one :model/TableUserSettings :table_id (:id imported-table)))))))))))))

(deftest import-published-table-without-database-creates-stub-database-test
  (testing "Importing a published table creates a stub database when the database doesn't exist on target"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (testing "export published table"
          (ts/with-db source-db
            (let [db   (ts/create! :model/Database :name "source-only-db")
                  coll (ts/create! :model/Collection :name "My Collection")
                  table (ts/create! :model/Table
                                    :name "published_table"
                                    :db_id (:id db))
                  _    (ts/create! :model/TableUserSettings
                                   :table_id (:id table)
                                   :is_published true
                                   :collection_id (:id coll))]
              (reset! serialized
                      (into [] (serdes.extract/extract
                                {:targets       [[:model/Collection (:id coll)]]
                                 :no-data-model true
                                 :no-settings   true}))))))
        (testing "import creates a stub database"
          (ts/with-db dest-db
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (let [stub (t2/select-one :model/Database :name "source-only-db")]
              (is (=? {:engine  :postgres
                       :details {}
                       :is_stub true}
                      stub))
              (testing "the published table is imported into the stub database"
                (let [table (t2/select-one :model/Table :name "published_table")]
                  (is (=? {:db_id (:id stub)}
                          table))
                  (is (true? (t2/select-one-fn :is_published :model/TableUserSettings :table_id (:id table)))))))))))))

(deftest database-is-stub-is-not-serialized-test
  (testing "`is_stub` is neither exported nor imported, so an import never turns a real database into a stub"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [stub (ts/create! :model/Database :name "Prod" :engine :postgres :details {} :is_stub true)]
            (reset! serialized (ts/extract-one "Database" (:id stub)))
            (is (not (contains? @serialized :is_stub)))))
        (ts/with-db dest-db
          (let [real (ts/create! :model/Database :name "Prod" :engine :postgres :details {:host "prod"})]
            (serdes.load/load-metabase! (ts/ingestion-in-memory [(assoc @serialized :is_stub true)]))
            (is (=? {:details {:host "prod"}
                     :is_stub false}
                    (t2/select-one :model/Database :id (:id real))))))))))

(deftest segment-minimal-required-properties-test
  (testing "Segment deserialized with only: entity_id, name, definition, creator_id"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db       (ts/create! :model/Database :name "my-db")
                table    (ts/create! :model/Table :name "customers" :db_id (:id db))
                field    (ts/create! :model/Field :name "age" :table_id (:id table))
                user     (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
                _segment (ts/create! :model/Segment :name "Minors"
                                     :definition (mbql5-segment-definition (:id db) (:id table) (:id field))
                                     :creator_id (:id user))]
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
        (let [minimal (mapv (fn [entity]
                              (if (= "Segment" (-> entity :serdes/meta last :model))
                                (select-keys entity [:serdes/meta :entity_id :name :definition :creator_id])
                                entity))
                            @serialized)]
          (ts/with-db dest-db
            (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
            (serdes.load/load-metabase! (ts/ingestion-in-memory minimal))
            (let [segment (t2/select-one :model/Segment :name "Minors")
                  table   (t2/select-one :model/Table :name "customers")]
              (is (some? segment))
              (is (= (:id table) (:table_id segment))))))))))

(deftest measure-minimal-required-properties-test
  (testing "Measure deserialized with only: entity_id, name, definition, creator_id"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db       (ts/create! :model/Database :name "my-db")
                table    (ts/create! :model/Table :name "sales" :db_id (:id db))
                field    (ts/create! :model/Field :name "amount" :table_id (:id table))
                user     (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
                _measure (ts/create! :model/Measure :name "Total Sales"
                                     :definition (mbql5-measure-definition (:id db) (:id table) (:id field))
                                     :creator_id (:id user))]
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
        (let [minimal (mapv (fn [entity]
                              (if (= "Measure" (-> entity :serdes/meta last :model))
                                (select-keys entity [:serdes/meta :entity_id :name :definition :creator_id])
                                entity))
                            @serialized)]
          (ts/with-db dest-db
            (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
            (serdes.load/load-metabase! (ts/ingestion-in-memory minimal))
            (let [measure (t2/select-one :model/Measure :name "Total Sales")
                  table   (t2/select-one :model/Table :name "sales")]
              (is (some? measure))
              (is (= (:id table) (:table_id measure))))))))))

(deftest card-minimal-required-properties-test
  (testing "Card deserialized with only: entity_id, name, display, dataset_query, visualization_settings, creator_id"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db    (ts/create! :model/Database :name "my-db")
                table (ts/create! :model/Table :name "customers" :db_id (:id db))
                user  (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
                _card (ts/create! :model/Card
                                  :collection_id nil
                                  :creator_id    (:id user)
                                  :name          "Example Card"
                                  :dataset_query (mbql5-query (:id db) (:id table))
                                  :display       :line)]
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
        (let [minimal (mapv (fn [entity]
                              (if (= "Card" (-> entity :serdes/meta last :model))
                                (select-keys entity [:serdes/meta :entity_id :name :display :dataset_query
                                                     :visualization_settings :creator_id])
                                entity))
                            @serialized)]
          (ts/with-db dest-db
            (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
            (serdes.load/load-metabase! (ts/ingestion-in-memory minimal))
            (let [card  (t2/select-one :model/Card :name "Example Card")
                  db    (t2/select-one :model/Database :name "my-db")
                  table (t2/select-one :model/Table :name "customers")]
              (is (some? card))
              (is (= (:id db) (:database_id card)))
              (is (= (:id table) (:table_id card)))
              (is (nil? (:source_card_id card)))
              (is (= :query (:query_type card))))))))))

(deftest transform-minimal-required-properties-test
  (testing "Transform deserialized with only: serdes/meta, entity_id, name, source, target"
    (mt/with-premium-features #{:transforms-basic}
      (let [serialized (atom nil)]
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            (t2/delete! :model/TransformTag)
            (let [db    (ts/create! :model/Database :name "my-db")
                  table (ts/create! :model/Table :name "customers" :db_id (:id db))
                  coll  (ts/create! :model/Collection :name "Transform Collection" :namespace :transforms)
                  _transform (ts/create! :model/Transform
                                         :name "Test Transform"
                                         :description "A test transform"
                                         :collection_id (:id coll)
                                         :source {:type :query
                                                  :query (mbql5-query (:id db) (:id table))}
                                         :target {:database (:id db)
                                                  :type "table"
                                                  :schema "public"
                                                  :name "target_table"})]
              (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
          (let [minimal (mapv (fn [entity]
                                (if (= "Transform" (-> entity :serdes/meta last :model))
                                  (select-keys entity [:serdes/meta :entity_id :name
                                                       :source :target])
                                  entity))
                              @serialized)]
            (ts/with-db dest-db
              (t2/delete! :model/TransformTag)
              (serdes.load/load-metabase! (ts/ingestion-in-memory minimal))
              (let [transform (t2/select-one :model/Transform :name "Test Transform")
                    db        (t2/select-one :model/Database :name "my-db")]
                (is (some? transform))
                (is (= (:id db) (:source_database_id transform)))))))))))

(deftest transform-unresolved-source-skipped-test
  (testing "Transform exported without its deleted source database is skipped on load"
    (mt/with-premium-features #{:transforms-basic}
      (let [serialized (atom nil)]
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            (t2/delete! :model/TransformTag)
            (let [db    (ts/create! :model/Database :name "my-db")
                  table (ts/create! :model/Table :name "customers" :db_id (:id db))]
              (ts/create! :model/Transform
                          :name "Unresolved Transform"
                          :source {:type :query
                                   :query (mbql5-query (:id db) (:id table))}
                          :target {:database (:id db)
                                   :type "table"
                                   :schema "public"
                                   :name "target_table"})
              (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
          (let [unresolved (mapv (fn [entity]
                                   (cond-> entity
                                     (= "Transform" (-> entity :serdes/meta last :model))
                                     (update :source #(-> %
                                                          (assoc :serdes/unresolved true)
                                                          (assoc-in [:query :database] nil)))))
                                 @serialized)]
            (ts/with-db dest-db
              (t2/delete! :model/TransformTag)
              (serdes.load/load-metabase! (ts/ingestion-in-memory unresolved))
              (is (not (t2/exists? :model/Transform :name "Unresolved Transform")))
              (is (t2/exists? :model/Database :name "my-db")))))))))

(deftest transform-checkpoint-field-remap-test
  (testing "checkpoint-filter-field-id survives serdes into an instance with different field IDs (GDGT-2906)"
    (mt/with-premium-features #{:transforms-basic}
      (let [serialized (atom nil)]
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            (t2/delete! :model/TransformTag)
            (let [db    (ts/create! :model/Database :name "my-db")
                  table (ts/create! :model/Table :name "customers" :db_id (:id db))
                  field (ts/create! :model/Field :name "updated_at" :table_id (:id table)
                                    :base_type :type/DateTime)
                  _     (ts/create! :model/Transform
                                    :name "Checkpoint Transform"
                                    :source {:type :query
                                             :query (mbql5-query (:id db) (:id table))
                                             :source-incremental-strategy {:type "checkpoint"
                                                                           :checkpoint-filter-field-id (:id field)
                                                                           :lookback {:value 4 :unit "day"}}}
                                    :target {:database (:id db)
                                             :type "table-incremental"
                                             :schema "public"
                                             :name "target_table"
                                             :target-incremental-strategy {:type "append"}})]
              (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
          (testing "the export contains a portable field ref, not a numeric ID"
            (let [transform (first (filter #(= "Transform" (-> % :serdes/meta last :model)) @serialized))]
              (is (= ["my-db" nil "customers" "updated_at"]
                     (get-in transform [:source :source-incremental-strategy :checkpoint-filter-field-id])))))
          (ts/with-db dest-db
            (t2/delete! :model/TransformTag)
            ;; shift the ID sequences so a raw numeric ID could not accidentally resolve
            (let [db    (ts/create! :model/Database :name "padding-db")
                  table (ts/create! :model/Table :name "padding" :db_id (:id db))]
              (ts/create! :model/Field :name "padding_field" :table_id (:id table)))
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (let [transform (t2/select-one :model/Transform :name "Checkpoint Transform")
                  field     (t2/select-one :model/Field :name "updated_at")]
              (is (some? transform))
              (is (some? field))
              (is (= (:id field)
                     (get-in transform [:source :source-incremental-strategy :checkpoint-filter-field-id]))
                  "the imported checkpoint field id points at the destination's field row")
              (testing "the lookback config rides along unchanged"
                (is (= {:value 4 :unit "day"}
                       (get-in transform [:source :source-incremental-strategy :lookback])))))))))))

(deftest transform-dangling-checkpoint-field-export-test
  (testing "a checkpoint field id whose field no longer exists is dropped from the export and doesn't fail the import (GDGT-2906)"
    (mt/with-premium-features #{:transforms-basic}
      (let [serialized (atom nil)]
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            (t2/delete! :model/TransformTag)
            (let [db    (ts/create! :model/Database :name "my-db")
                  table (ts/create! :model/Table :name "customers" :db_id (:id db))
                  _     (ts/create! :model/Transform
                                    :name "Stale Checkpoint Transform"
                                    :source {:type :query
                                             :query (mbql5-query (:id db) (:id table))
                                             :source-incremental-strategy {:type "checkpoint"
                                                                           :checkpoint-filter-field-id 999999999}}
                                    :target {:database (:id db)
                                             :type "table-incremental"
                                             :schema "public"
                                             :name "target_table"
                                             :target-incremental-strategy {:type "append"}})]
              (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
          (testing "the dangling id is dropped rather than exported as a local number or a broken field ref"
            (let [transform (first (filter #(= "Transform" (-> % :serdes/meta last :model)) @serialized))]
              (is (= {:type "checkpoint"}
                     (get-in transform [:source :source-incremental-strategy])))))
          (ts/with-db dest-db
            (t2/delete! :model/TransformTag)
            (testing "a local id an older export carried is imported as is"
              (serdes.load/load-metabase!
               (ts/ingestion-in-memory
                (mapv #(cond-> %
                         (= "Transform" (-> % :serdes/meta last :model))
                         (assoc-in [:source :source-incremental-strategy :checkpoint-filter-field-id] 999999999))
                      @serialized)))
              (is (= 999999999
                     (get-in (t2/select-one :model/Transform :name "Stale Checkpoint Transform")
                             [:source :source-incremental-strategy :checkpoint-filter-field-id]))))))))))

(defn- root-cause-message [^Throwable e]
  (ex-message (last (take-while some? (iterate ex-cause e)))))

(deftest archived-transforms-folder-load-test
  (testing "An import refuses an archived transforms folder, and so the transforms in it"
    (mt/with-premium-features #{:transforms-basic}
      (let [serialized (atom nil)]
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            (t2/delete! :model/TransformTag)
            (let [db      (ts/create! :model/Database :name "my-db")
                  table   (ts/create! :model/Table :name "customers" :db_id (:id db))
                  folder! (fn [folder-name archived? transform-name]
                            (let [folder (ts/create! :model/Collection
                                                     :name folder-name
                                                     :namespace "transforms"
                                                     :archived archived?
                                                     :archived_directly (when archived? true))]
                              (ts/create! :model/Transform
                                          :name transform-name
                                          :collection_id (:id folder)
                                          :source {:type :query :query (mbql5-query (:id db) (:id table))}
                                          :target {:database (:id db) :type "table" :schema "public" :name transform-name})))]
              (folder! "Archived folder" true "archived_transform")
              (folder! "Live folder" false "live_transform")
              (reset! serialized (into [] (serdes.extract/extract {})))))
          (ts/with-db dest-db
            (t2/delete! :model/TransformTag)
            (testing "without continue-on-error the import fails and names the folder"
              (let [e (is (thrown? clojure.lang.ExceptionInfo
                                   (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))))]
                (is (= "Transforms folder \"Archived folder\" is archived and cannot be imported. Delete it in the source, or unarchive it there, and export again."
                       (root-cause-message e)))))
            (testing "with continue-on-error the rest loads"
              (let [{:keys [errors]} (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized)
                                                                 :continue-on-error true)]
                (is (= 2 (count errors))
                    "one error for the folder's own file and one for its transform")
                (is (= #{"Live folder"}
                       (t2/select-fn-set :name :model/Collection :namespace "transforms")))
                (is (= #{"live_transform"}
                       (t2/select-fn-set :name :model/Transform))))))
          (testing "a local folder that is unarchived stays unarchived"
            (ts/with-db source-db
              (t2/update! :model/Collection :name "Archived folder" {:archived false :archived_directly nil})
              (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized) :continue-on-error true)
              (is (false? (t2/select-one-fn :archived :model/Collection :name "Archived folder"))))))))))

(deftest transform-checkpoint-field-stub-test
  (testing "a checkpoint field missing from the archive and the instance is stubbed, so the transform imports"
    (mt/with-premium-features #{:transforms-basic}
      (let [serialized (atom nil)]
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            (t2/delete! :model/TransformTag)
            (let [db    (ts/create! :model/Database :name "my-db")
                  table (ts/create! :model/Table :name "customers" :db_id (:id db))
                  field (ts/create! :model/Field :name "updated_at" :table_id (:id table)
                                    :base_type :type/DateTime)]
              (ts/create! :model/Transform
                          :name "Checkpoint Transform"
                          :source {:type :query
                                   :query (mbql5-query (:id db) (:id table))
                                   :source-incremental-strategy {:type                       "checkpoint"
                                                                 :checkpoint-filter-field-id (:id field)}}
                          :target {:database (:id db)
                                   :type "table-incremental"
                                   :schema "public"
                                   :name "target_table"
                                   :target-incremental-strategy {:type "append"}})
              (reset! serialized (->> (serdes.extract/extract {:include-h2? true})
                                      (remove #(let [[model id] (serialization/key-of %)]
                                                 (and (= :model/Field model) (= "updated_at" (last id)))))
                                      vec))))
          (ts/with-db dest-db
            (t2/delete! :model/TransformTag)
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (let [field (t2/select-one :model/Field :name "updated_at")]
              (is (some? field))
              (is (= (:id field)
                     (get-in (t2/select-one :model/Transform :name "Checkpoint Transform")
                             [:source :source-incremental-strategy :checkpoint-filter-field-id]))))))))))

(defn- extract-merge-transform!
  "Creates a merge-strategy Transform keyed on `target_table.id` in the current app DB and returns its extraction."
  []
  (t2/delete! :model/TransformTag)
  (let [db           (ts/create! :model/Database :name "my-db")
        source-table (ts/create! :model/Table :name "customers" :db_id (:id db))
        target-table (ts/create! :model/Table :name "target_table" :schema "public" :db_id (:id db))
        key-field    (ts/create! :model/Field :name "id" :table_id (:id target-table) :base_type :type/Integer)]
    (ts/create! :model/Transform
                :name "Merge Transform"
                :source {:type  :query
                         :query (mbql5-query (:id db) (:id source-table))}
                :target {:database                    (:id db)
                         :type                        "table-incremental"
                         :schema                      "public"
                         :name                        "target_table"
                         :target-incremental-strategy {:type       "merge"
                                                       :unique-key [{:name "id" :field-id (:id key-field)}]}})
    (into [] (serdes.extract/extract {:include-h2? true}))))

(defn- merge-transform-unique-key
  "The unique key of the merge Transform among `entities`."
  [entities]
  (get-in (first (by-model entities "Transform")) [:target :target-incremental-strategy :unique-key]))

(deftest transform-merge-key-names-only-test
  (testing "merge unique-key travels by column name only, so import creates no stub target table"
    (mt/with-premium-features #{:transforms-basic}
      (let [serialized (atom nil)]
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            (reset! serialized (->> (extract-merge-transform!)
                                    (remove #(let [id (second (serialization/key-of %))]
                                               (and (vector? id) (= "target_table" (get id 2)))))
                                    vec)))
          (testing "export carries column names without field ids"
            (is (= [{:name "id"}]
                   (merge-transform-unique-key @serialized))))
          (ts/with-db dest-db
            (t2/delete! :model/TransformTag)
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (is (= [{:name "id"}]
                   (get-in (t2/select-one :model/Transform :name "Merge Transform")
                           [:target :target-incremental-strategy :unique-key])))
            (is (not (t2/exists? :model/Table :name "target_table")))))))))

(deftest table-created-by-transform-load-test
  (testing "Table created by a Transform can be imported via serialization (GDGT-2444)"
    (mt/with-premium-features #{:transforms-basic}
      (let [serialized (atom nil)]
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            (t2/delete! :model/TransformTag)
            (let [db        (ts/create! :model/Database :name "my-db")
                  _         (ts/create! :model/Transform
                                        :name "Hello Transform"
                                        :source {:type :query
                                                 :query (lib/native-query (lib-be/application-database-metadata-provider (:id db))
                                                                          "select 'hello' message")}
                                        :target {:database (:id db)
                                                 :type "table"
                                                 :schema "public"
                                                 :name "hello_transforms_world"})]
              (ts/create! :model/Table
                          :name "hello_transforms_world"
                          :db_id (:id db)
                          :schema "public")
              (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
          (ts/with-db dest-db
            (t2/delete! :model/TransformTag)
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (let [transform (t2/select-one :model/Transform :name "Hello Transform")
                  table     (t2/select-one :model/Table :name "hello_transforms_world")]
              (is (some? transform))
              (is (some? table)))))))))

(deftest dashboard-minimal-required-properties-test
  (testing "Dashboard deserialized with only: serdes/meta, entity_id, name, creator_id"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [_dash (ts/create! :model/Dashboard :name "Test Dashboard")]
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
        (let [minimal (mapv (fn [entity]
                              (if (= "Dashboard" (-> entity :serdes/meta last :model))
                                (select-keys entity [:serdes/meta :entity_id :name :creator_id])
                                entity))
                            @serialized)]
          (ts/with-db dest-db
            (serdes.load/load-metabase! (ts/ingestion-in-memory minimal))
            (let [dashboard (t2/select-one :model/Dashboard :name "Test Dashboard")]
              (is (some? dashboard)))))))))

(deftest dashboard-with-dashcard-minimal-required-properties-test
  (testing "DashboardCard minimal required properties: serdes/meta, entity_id, row, col, size_x, size_y"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [dash (ts/create! :model/Dashboard :name "Test Dashboard")
                _dc  (ts/create! :model/DashboardCard :dashboard_id (:id dash))]
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
        (let [minimal (mapv (fn [entity]
                              (let [model (-> entity :serdes/meta last :model)]
                                (case model
                                  "Dashboard" (-> (select-keys entity [:serdes/meta :entity_id :name :creator_id
                                                                       :dashcards])
                                                  (update :dashcards
                                                          (fn [dcs]
                                                            (mapv #(select-keys % [:serdes/meta :entity_id
                                                                                   :row :col :size_x :size_y])
                                                                  dcs))))
                                  entity)))
                            @serialized)]
          (ts/with-db dest-db
            (serdes.load/load-metabase! (ts/ingestion-in-memory minimal))
            (let [dashboard (t2/select-one :model/Dashboard :name "Test Dashboard")
                  dashcards (t2/select :model/DashboardCard :dashboard_id (:id dashboard))]
              (is (some? dashboard))
              (is (= 1 (count dashcards))))))))))

(deftest dashcard-series-minimal-required-properties-test
  (testing "DashboardCardSeries minimal required properties: card_id, position"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [dash         (ts/create! :model/Dashboard :name "Test Dashboard")
                card         (ts/create! :model/Card :name "Main Card")
                series-card  (ts/create! :model/Card :name "Series Card")
                dc           (ts/create! :model/DashboardCard :dashboard_id (:id dash) :card_id (:id card))
                _series      (ts/create! :model/DashboardCardSeries :dashboardcard_id (:id dc)
                                         :card_id (:id series-card) :position 0)]
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))))
        (let [minimal (mapv (fn [entity]
                              (let [model (-> entity :serdes/meta last :model)]
                                (case model
                                  "Dashboard"     (-> (select-keys entity [:serdes/meta :entity_id :name :creator_id
                                                                           :dashcards])
                                                      (update :dashcards
                                                              (fn [dcs]
                                                                (mapv (fn [dc]
                                                                        (-> (select-keys dc [:serdes/meta :entity_id
                                                                                             :row :col :size_x :size_y
                                                                                             :card_id :series])
                                                                            (update :series
                                                                                    (fn [ss]
                                                                                      (mapv #(select-keys % [:card_id :position])
                                                                                            ss)))))
                                                                      dcs))))
                                  entity)))
                            @serialized)]
          (ts/with-db dest-db
            (serdes.load/load-metabase! (ts/ingestion-in-memory minimal))
            (let [dashboard (t2/select-one :model/Dashboard :name "Test Dashboard")
                  dashcards (t2/select :model/DashboardCard :dashboard_id (:id dashboard))
                  series    (t2/select :model/DashboardCardSeries :dashboardcard_id (:id (first dashcards)))]
              (is (some? dashboard))
              (is (= 1 (count dashcards)))
              (is (= 1 (count series))))))))))

(deftest channel-roundtrip-test
  (testing "a channel is serialized and deserialized correctly"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (testing "extraction succeeds"
          (ts/with-db source-db
            (ts/create! :model/Channel :name "Test Email Channel"
                        :type :channel/email
                        :details {}
                        :description "A test email channel")
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))
            (is (some (fn [entity] (= [:model/Channel "Test Email Channel"] (serialization/key-of entity)))
                      @serialized))))
        (testing "loading into an empty database succeeds"
          (ts/with-db dest-db
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (let [channels (t2/select :model/Channel :name "Test Email Channel")]
              (is (= 1 (count channels)))
              (is (= "Test Email Channel" (:name (first channels))))
              (is (= :channel/email (:type (first channels))))
              (is (= "A test email channel" (:description (first channels)))))))
        (testing "loading again does not duplicate"
          (ts/with-db dest-db
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (is (= 1 (t2/count :model/Channel :name "Test Email Channel")))))))))

(deftest metabot-roundtrip-test
  (testing "a metabot is serialized and deserialized correctly"
    (let [serialized (atom nil)
          metabot-eid (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (testing "extraction succeeds"
          (ts/with-db source-db
            (let [mb (ts/create! :model/Metabot :name "Test Bot"
                                 :description "A test metabot"
                                 :use_verified_content false)]
              (reset! metabot-eid (:entity_id mb)))
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true :include-metabot true})))
            (is (some (fn [entity] (= [:model/Metabot @metabot-eid] (serialization/key-of entity)))
                      @serialized))))
        (testing "loading into an empty database succeeds"
          (ts/with-db dest-db
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (let [metabots (t2/select :model/Metabot :entity_id @metabot-eid)]
              (is (= 1 (count metabots)))
              (is (= "Test Bot" (:name (first metabots))))
              (is (= "A test metabot" (:description (first metabots)))))))
        (testing "loading again does not duplicate"
          (ts/with-db dest-db
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (is (= 1 (t2/count :model/Metabot :entity_id @metabot-eid)))))))))

(deftest metabot-prompt-reimport-with-another-model-test
  (testing "reimporting a prompt whose exported model differs from the one the import derived keeps the derived one"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db      (ts/create! :model/Database :name "my-db")
                table   (ts/create! :model/Table :name "orders" :db_id (:id db))
                _       (ts/create! :model/Field :name "id" :table_id (:id table))
                user    (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
                card    (ts/create! :model/Card
                                    :collection_id nil
                                    :creator_id    (:id user)
                                    :name          "Orders Metric"
                                    :type          :metric
                                    :dataset_query (mbql5-query (:id db) (:id table))
                                    :display       :scalar)
                metabot (ts/create! :model/Metabot :name "Test Bot" :use_verified_content false)]
            (ts/create! :model/MetabotPrompt
                        :metabot_id (:id metabot)
                        :card_id    (:id card)
                        :model      :metric
                        :prompt     "How many orders?")
            ;; An export whose prompt model no longer matches its Card, as a stale prompt on the source gives. Prompts
            ;; export nested under their Metabot.
            (reset! serialized (mapv (fn [entity]
                                       (cond-> entity
                                         (= "Metabot" (-> entity :serdes/meta last :model))
                                         (update :prompts (partial mapv #(assoc % :model "model")))))
                                     (serdes.extract/extract {:include-h2? true, :include-metabot true})))
            (is (=? [{:prompts [{:model "model"}]}]
                    (filter #(= "Test Bot" (:name %)) @serialized)))))
        (ts/with-db dest-db
          (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
          (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
          (is (= :metric (t2/select-one-fn :model :model/MetabotPrompt :prompt "How many orders?")))
          (testing "loading again succeeds"
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (is (=? [{:model :metric}]
                    (t2/select :model/MetabotPrompt :prompt "How many orders?")))))))))

(deftest channel-minimal-required-properties-test
  (testing "Channel deserialized with only: name, type, details"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (ts/create! :model/Channel :name "Minimal Channel"
                      :type :channel/email
                      :details {}
                      :description "Some description")
          (reset! serialized (into [] (serdes.extract/extract {:include-h2? true}))))
        (let [minimal (mapv (fn [entity]
                              (if (= "Channel" (-> entity :serdes/meta last :model))
                                (select-keys entity [:serdes/meta :name :type :details])
                                entity))
                            @serialized)]
          (ts/with-db dest-db
            (serdes.load/load-metabase! (ts/ingestion-in-memory minimal))
            (let [channel (t2/select-one :model/Channel :name "Minimal Channel")]
              (is (some? channel))
              (is (= :channel/email (:type channel))))))))))

(deftest metabot-minimal-required-properties-test
  (testing "Metabot deserialized with only: entity_id, name"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (ts/create! :model/Metabot :name "Minimal Bot"
                      :description "Some description"
                      :use_verified_content false)
          (reset! serialized (into [] (serdes.extract/extract {:include-h2? true :include-metabot true}))))
        (let [minimal (mapv (fn [entity]
                              (if (= "Metabot" (-> entity :serdes/meta last :model))
                                (select-keys entity [:serdes/meta :entity_id :name])
                                entity))
                            @serialized)]
          (ts/with-db dest-db
            (serdes.load/load-metabase! (ts/ingestion-in-memory minimal))
            (let [metabot (t2/select-one :model/Metabot :name "Minimal Bot")]
              (is (some? metabot))
              (is (= "Minimal Bot" (:name metabot))))))))))

;;; ===========================================================================
;;; Round-trip tests for stripped fields
;;;
;;; Export now omits table_id, database_id, query_type, source_card_id from
;;; Cards, and table_id from Segments/Measures. These tests verify the full
;;; export → import round-trip backfills the fields correctly.
;;; ===========================================================================

(deftest card-stripped-fields-round-trip-test
  (testing "Card round-trip: stripped fields (table_id, database_id, query_type) are backfilled on import"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db    (ts/create! :model/Database :name "my-db")
                table (ts/create! :model/Table :name "orders" :db_id (:id db))
                _     (ts/create! :model/Field :name "id" :table_id (:id table))
                user  (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
                _card (ts/create! :model/Card
                                  :collection_id nil
                                  :creator_id    (:id user)
                                  :name          "Round Trip Card"
                                  :dataset_query (mbql5-query (:id db) (:id table))
                                  :display       :table)]
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))
            ;; Verify the fields are actually stripped from export
            (let [card-ser (first (filter #(= "Card" (-> % :serdes/meta last :model)) @serialized))]
              (is (not (contains? card-ser :table_id)) "table_id should be stripped from export")
              (is (not (contains? card-ser :database_id)) "database_id should be stripped from export")
              (is (not (contains? card-ser :query_type)) "query_type should be stripped from export"))))
        (ts/with-db dest-db
          (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
          (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
          (let [card  (t2/select-one :model/Card :name "Round Trip Card")
                db    (t2/select-one :model/Database :name "my-db")
                table (t2/select-one :model/Table :name "orders")]
            (is (some? card))
            (is (= (:id db) (:database_id card)) "database_id backfilled from query")
            (is (= (:id table) (:table_id card)) "table_id backfilled from query")
            (is (= :query (:query_type card)) "query_type backfilled from query")
            (is (nil? (:source_card_id card)) "source_card_id nil for table-based query")))))))

(deftest segment-stripped-fields-round-trip-test
  (testing "Segment round-trip: stripped table_id is backfilled from definition on import"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db       (ts/create! :model/Database :name "my-db")
                table    (ts/create! :model/Table :name "customers" :db_id (:id db))
                field    (ts/create! :model/Field :name "age" :table_id (:id table))
                user     (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
                _segment (ts/create! :model/Segment :name "Minors"
                                     :definition (mbql5-segment-definition (:id db) (:id table) (:id field))
                                     :creator_id (:id user))]
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))
            (let [seg-ser (first (filter #(= "Segment" (-> % :serdes/meta last :model)) @serialized))]
              (is (not (contains? seg-ser :table_id)) "table_id should be stripped from export"))))
        (ts/with-db dest-db
          (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
          (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
          (let [segment (t2/select-one :model/Segment :name "Minors")
                table   (t2/select-one :model/Table :name "customers")]
            (is (some? segment))
            (is (= (:id table) (:table_id segment)) "table_id backfilled from definition")))))))

(deftest measure-stripped-fields-round-trip-test
  (testing "Measure round-trip: stripped table_id is backfilled from definition on import"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db       (ts/create! :model/Database :name "my-db")
                table    (ts/create! :model/Table :name "sales" :db_id (:id db))
                field    (ts/create! :model/Field :name "amount" :table_id (:id table))
                user     (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
                _measure (ts/create! :model/Measure :name "Total Sales"
                                     :definition (mbql5-measure-definition (:id db) (:id table) (:id field))
                                     :creator_id (:id user))]
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))
            (let [msr-ser (first (filter #(= "Measure" (-> % :serdes/meta last :model)) @serialized))]
              (is (not (contains? msr-ser :table_id)) "table_id should be stripped from export"))))
        (ts/with-db dest-db
          (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
          (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
          (let [measure (t2/select-one :model/Measure :name "Total Sales")
                table   (t2/select-one :model/Table :name "sales")]
            (is (some? measure))
            (is (= (:id table) (:table_id measure)) "table_id backfilled from definition")))))))

;;; ---------------------------------------------------------------------------
;;; Keep-side round-trips: fields that cannot be derived are exported and then
;;; correctly resolved on import.
;;; ---------------------------------------------------------------------------

(deftest card-kept-fields-round-trip-test
  (testing "Card round-trip: database_id is exported and resolved when dataset_query is empty"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db   (ts/create! :model/Database :name "my-db")
                user (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
                ;; Empty dataset_query — populate-query-fields does not run, so database_id
                ;; comes only from the explicit field we pass.
                _card (ts/create! :model/Card
                                  :collection_id nil
                                  :creator_id    (:id user)
                                  :name          "Empty Query Card"
                                  :database_id   (:id db)
                                  :dataset_query {}
                                  :display       :table)]
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))
            (let [card-ser (first (filter #(= "Card" (-> % :serdes/meta last :model)) @serialized))]
              (is (contains? card-ser :database_id) "database_id exported — not derivable from empty query"))))
        (ts/with-db dest-db
          (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
          (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
          (let [card (t2/select-one :model/Card :name "Empty Query Card")
                db   (t2/select-one :model/Database :name "my-db")]
            (is (some? card))
            (is (= (:id db) (:database_id card)) "database_id resolved from exported portable ref")))))))

(deftest card-broken-query-exports-kept-fields-test
  (testing "Card with a non-empty but broken dataset_query still exports database_id"
    (ts/with-dbs [source-db _dest-db]
      (ts/with-db source-db
        (let [db   (ts/create! :model/Database :name "my-db")
              user (ts/create! :model/User :first_name "Tom" :last_name "Scholz" :email "tom@bost.on")
              card (ts/create! :model/Card
                               :creator_id    (:id user)
                               :name          "Broken Query Card"
                               :database_id   (:id db)
                               :dataset_query {}
                               :display       :table)]
          ;; Corrupt dataset_query to a non-empty but structurally broken value, bypassing the
          ;; model hooks. This simulates a card whose query became malformed after migrations.
          (t2/query {:update (t2/table-name :model/Card)
                     :set    {:dataset_query (json/encode {:broken true})}
                     :where  [:= :id (:id card)]})
          (let [serialized (into [] (serdes.extract/extract {:include-h2? true}))
                card-ser   (first (filter #(= "Card" (-> % :serdes/meta last :model)) serialized))]
            (is (not (contains? card-ser :table_id))    "table_id always skipped for cards — re-derived on import")
            (is (contains? card-ser :database_id) "database_id exported — not derivable from broken query")))))))

(deftest library-subcollection-round-trip-test
  (testing "Library subcollection structure and types are preserved through serdes round-trip"
    (let [serialized (atom nil)
          library    (atom nil)
          data-root  (atom nil)
          metrics-root (atom nil)
          data-sub   (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (testing "extraction of library hierarchy"
          (ts/with-db source-db
            (reset! library      (ts/create! :model/Collection
                                             :name      "Library"
                                             :type      collection/library-collection-type
                                             :location  "/"
                                             :entity_id @#'collection/library-entity-id))
            (reset! data-root    (ts/create! :model/Collection
                                             :name      "Data"
                                             :type      collection/library-data-collection-type
                                             :location  (format "/%d/" (:id @library))
                                             :entity_id @#'collection/library-data-entity-id))
            (reset! metrics-root (ts/create! :model/Collection
                                             :name      "Metrics"
                                             :type      collection/library-metrics-collection-type
                                             :location  (format "/%d/" (:id @library))
                                             :entity_id @#'collection/library-metrics-entity-id))
            (reset! data-sub     (ts/create! :model/Collection
                                             :name     "Sales Tables"
                                             :type     collection/library-data-collection-type
                                             :location (format "/%d/%d/" (:id @library) (:id @data-root))))
            (reset! serialized (into [] (serdes.extract/extract {:include-h2? true})))
            (is (some (fn [entity] (= [:model/Collection (:entity_id @library)] (serialization/key-of entity)))
                      @serialized))))
        (testing "loading into destination preserves library structure"
          (ts/with-db dest-db
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (let [lib-dest     (t2/select-one :model/Collection :entity_id (:entity_id @library))
                  data-dest    (t2/select-one :model/Collection :entity_id (:entity_id @data-root))
                  metrics-dest (t2/select-one :model/Collection :entity_id (:entity_id @metrics-root))
                  sub-dest     (t2/select-one :model/Collection :entity_id (:entity_id @data-sub))]
              (testing "all collections exist"
                (is (some? lib-dest))
                (is (some? data-dest))
                (is (some? metrics-dest))
                (is (some? sub-dest)))
              (testing "types are preserved"
                (is (= collection/library-collection-type (:type lib-dest)))
                (is (= collection/library-data-collection-type (:type data-dest)))
                (is (= collection/library-metrics-collection-type (:type metrics-dest)))
                (is (= collection/library-data-collection-type (:type sub-dest))))
              (testing "parent-child hierarchy is correct"
                (is (= "/" (:location lib-dest)))
                (is (= (format "/%d/" (:id lib-dest)) (:location data-dest)))
                (is (= (format "/%d/" (:id lib-dest)) (:location metrics-dest)))
                (is (= (format "/%d/%d/" (:id lib-dest) (:id data-dest)) (:location sub-dest)))))))))))

(deftest library-import-across-locales-test
  (mt/with-premium-features #{:library}
    (doseq [[export-locale import-locale] [[:model/en "fr"] ["fr" "en"]]]
      (testing (format "Library exported under %s loads under %s" export-locale import-locale)
        (let [serialized (atom nil)]
          (ts/with-dbs [source-db dest-db]
            (ts/with-db source-db
              (collection/create-library-collection!)
              (mt/with-user-locale export-locale
                (reset! serialized (into [] (serdes.extract/extract {:include-h2? true :no-settings true})))))
            (ts/with-db dest-db
              (collection/create-library-collection!)
              (mt/with-user-locale import-locale
                (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized)))
              (is (= "Library"
                     (t2/select-one-fn :name (t2/table-name :model/Collection) :entity_id collection/library-entity-id))))))))))

(deftest library-import-preserves-existing-permissions-test
  (testing "Importing library subcollections does not overwrite existing permissions on destination"
    (let [serialized (atom nil)
          eid-data   "testdataeid0000000000"
          eid-sub    "testsubeid00000000000"]
      (ts/with-dbs [source-db dest-db]
        (testing "extract from source"
          (ts/with-db source-db
            (let [data-coll (ts/create! :model/Collection
                                        :name      "Data"
                                        :type      collection/library-data-collection-type
                                        :location  "/"
                                        :entity_id eid-data)
                  _sub-coll (ts/create! :model/Collection
                                        :name     "Sales Tables"
                                        :type     collection/library-data-collection-type
                                        :location (format "/%d/" (:id data-coll))
                                        :entity_id eid-sub)]
              (reset! serialized (into [] (serdes.extract/extract {:include-h2? true}))))))
        (testing "pre-populate dest with same collections and custom permissions"
          (ts/with-db dest-db
            (let [data-dest (ts/create! :model/Collection
                                        :name      "Data"
                                        :type      collection/library-data-collection-type
                                        :location  "/"
                                        :entity_id eid-data)
                  sub-dest  (ts/create! :model/Collection
                                        :name     "Sales Tables"
                                        :type     collection/library-data-collection-type
                                        :location (format "/%d/" (:id data-dest))
                                        :entity_id eid-sub)
                  group     (ts/create! :model/PermissionsGroup :name "Custom Group")]
              (perms/grant-collection-readwrite-permissions! group data-dest)
              (perms/grant-collection-read-permissions! group sub-dest)
              (let [perms-before (set (map #(select-keys % [:group_id :object])
                                           (t2/select :model/Permissions
                                                      :object [:like (format "/collection/%d/%%" (:id data-dest))])))]
                (testing "custom permissions exist before import"
                  (is (seq perms-before)))
                (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
                (let [data-after (t2/select-one :model/Collection :entity_id eid-data)
                      perms-after (set (map #(select-keys % [:group_id :object])
                                            (t2/select :model/Permissions
                                                       :object [:like (format "/collection/%d/%%" (:id data-after))])))]
                  (testing "collection still exists with same ID"
                    (is (= (:id data-dest) (:id data-after))))
                  (testing "permissions are unchanged after import"
                    (is (= perms-before perms-after))))))))))))

(deftest dynamic-goals-round-trip-test
  (testing "a card goal referencing another card round-trips onto the destination card's id"
    (let [serialized (atom nil)
          source1s   (atom nil)
          card1s     (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [coll (ts/create! :model/Collection :name "Goals")]
            (reset! source1s (ts/create! :model/Card :name "Target Revenue" :collection_id (:id coll)))
            (reset! card1s   (ts/create! :model/Card
                                         :name "Revenue"
                                         :collection_id (:id coll)
                                         :visualization_settings
                                         {:graph.goal_value {:id (:id @source1s) :type "card" :column "total"}})))
          (reset! serialized (into [] (serdes.extract/extract {:include-h2? true :no-settings true}))))
        (let [exported-card (first (filter #(= "Revenue" (:name %)) (by-model @serialized "Card")))]
          (testing "the exported goal carries the referenced card's entity id"
            (is (= {:id (:entity_id @source1s) :type "card" :column "total"}
                   (-> exported-card :visualization_settings :graph.goal_value))))
          (testing "the referenced card is declared as a dependency"
            (is (contains? (first (serialization/import-dependencies :model/Card [exported-card]))
                           [:model/Card (:entity_id @source1s)]))))
        (testing "loading remaps the goal onto the destination card's id"
          (ts/with-db dest-db
            ;; one filler per source card pushes every loaded card's id past the source's, so a goal id left raw
            ;; can't land on the right card by coincidence
            (dotimes [_ 2] (ts/create! :model/Card :name "Filler"))
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (let [source1d (t2/select-one :model/Card :name "Target Revenue")
                  card1d   (t2/select-one :model/Card :name "Revenue")]
              (is (not= (:id @source1s) (:id source1d)))
              (is (= {:id (:id source1d) :type "card" :column "total"}
                     (:graph.goal_value (:visualization_settings card1d)))))))))))

(deftest card-dynamic-goal-round-trip-test
  ;; root-collection cards: a card-targeted export doesn't carry the card's collection
  (testing "exporting a card brings along the card its goal reads from"
    (let [serialized (atom nil)]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [source (ts/create! :model/Card :name "Target Revenue")
                card   (ts/create! :model/Card
                                   :name "Revenue"
                                   :visualization_settings
                                   {:graph.goal_value {:id (:id source) :type "card" :column "total"}})]
            (reset! serialized (into [] (serdes.extract/extract {:targets       [[:model/Card (:id card)]]
                                                                 :include-h2?   true
                                                                 :no-settings   true
                                                                 :no-data-model true
                                                                 :no-transforms true})))))
        (testing "loading remaps the goal onto the imported source card's id"
          (ts/with-db dest-db
            ;; push loaded ids past the source's so a goal id left raw can't land on the right card by coincidence
            (dotimes [_ 2] (ts/create! :model/Card :name "Filler"))
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (let [source-d (t2/select-one :model/Card :name "Target Revenue")]
              (is (pos-int? (:id source-d)))
              (is (= {:id (:id source-d) :type "card" :column "total"}
                     (:graph.goal_value (:visualization_settings
                                         (t2/select-one :model/Card :name "Revenue"))))))))))))

(deftest visualizer-dashcard-dynamic-goals-round-trip-test
  (testing "a goal nested in a visualizer dashcard round-trips onto the destination card's id"
    (let [serialized (atom nil)
          source1s   (atom nil)
          goal       (fn [card] {:id (:id card) :type "card" :column "total"})
          nested     (fn [dashcard] (get-in dashcard [:visualization_settings :visualization :settings]))]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [coll  (ts/create! :model/Collection :name "Goals")
                card1 (ts/create! :model/Card :name "Revenue" :collection_id (:id coll))
                dash1 (ts/create! :model/Dashboard :name "Viz goal" :collection_id (:id coll))]
            (reset! source1s (ts/create! :model/Card :name "Target Revenue" :collection_id (:id coll)))
            (ts/create! :model/DashboardCard
                        :dashboard_id (:id dash1)
                        :card_id      (:id card1)
                        :visualization_settings
                        {:visualization {:display             "line"
                                         :columnValuesMapping {:COLUMN_1 [{:sourceId     (str "card:" (:id card1))
                                                                           :originalName "TOTAL"
                                                                           :name         "COLUMN_1"}]}
                                         :settings            {:graph.show_goal  true
                                                               :graph.goal_value (goal @source1s)}}}))
          (reset! serialized (into [] (serdes.extract/extract {:include-h2? true :no-settings true}))))
        (let [exported-dash (first (filter #(= "Viz goal" (:name %)) (by-model @serialized "Dashboard")))]
          (testing "the exported goal carries the referenced card's entity id"
            (is (= {:id (:entity_id @source1s) :type "card" :column "total"}
                   (-> exported-dash :dashcards first nested :graph.goal_value))))
          (testing "the referenced card is declared as a dependency"
            (is (contains? (first (serialization/import-dependencies :model/Dashboard [exported-dash]))
                           [:model/Card (:entity_id @source1s)]))))
        (testing "loading remaps the goal onto the destination card's id"
          (ts/with-db dest-db
            ;; one filler per source card pushes every loaded card's id past the source's, so a goal id left raw
            ;; can't land on the right card by coincidence
            (dotimes [_ 2] (ts/create! :model/Card :name "Filler"))
            (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
            (let [source1d (t2/select-one :model/Card :name "Target Revenue")
                  dash1d   (t2/select-one :model/Dashboard :name "Viz goal")]
              (is (not= (:id @source1s) (:id source1d)))
              (is (= (goal source1d)
                     (:graph.goal_value (nested (t2/select-one :model/DashboardCard
                                                               :dashboard_id (:id dash1d)))))))))))))

(deftest glossary-round-trip-test
  (let [serialized (atom nil)
        eid        (atom nil)]
    (ts/with-dbs [source-db dest-db]
      (ts/with-db source-db
        (let [entry (ts/create! :model/Glossary :term "ARR" :definition "Annual recurring revenue")]
          (reset! eid (:entity_id entry))
          (reset! serialized (into [] (serdes.extract/extract {:include-h2? true :no-settings true})))))
      (testing "the export is keyed on entity_id"
        (is (contains? (ids-by-model @serialized "Glossary") @eid)))
      (testing "importing into an empty app db reproduces the term, definition and entity_id"
        (ts/with-db dest-db
          (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
          (is (=? [{:term "ARR" :definition "Annual recurring revenue" :entity_id @eid}]
                  (t2/select :model/Glossary)))))
      (testing "importing again updates in place rather than duplicating"
        (ts/with-db dest-db
          (serdes.load/load-metabase! (ts/ingestion-in-memory @serialized))
          (is (= 1 (t2/count :model/Glossary))))))))

(deftest transform-job-active-is-local-test
  (mt/with-premium-features #{:transforms-basic}
    (mt/with-temp [:model/TransformJob {built-in-id :id} {:name          "built-in"
                                                          :schedule      "0 0 * * * ? *"
                                                          :built_in_type "hourly"
                                                          :active        false}
                   :model/TransformJob {custom-id :id}   {:name     "custom"
                                                          :schedule "0 0 * * * ? *"
                                                          :active   false}]
      (testing "an export has no active"
        (is (not (contains? (ts/extract-one "TransformJob" built-in-id) :active)))
        (is (not (contains? (ts/extract-one "TransformJob" custom-id) :active))))
      (let [import! (fn [job-id active]
                      (serdes.load/load-metabase!
                       (ts/ingestion-in-memory [(assoc (ts/extract-one "TransformJob" job-id) :active active)]))
                      (t2/select-one [:model/TransformJob :active :built_in_type] :id job-id))]
        (testing "an import keeps active on an existing built-in job"
          (is (=? {:active false :built_in_type "hourly"} (import! built-in-id true)))
          (t2/update! (t2/table-name :model/TransformJob) :id built-in-id {:active true})
          (is (=? {:active true :built_in_type "hourly"} (import! built-in-id false))))
        (testing "an import keeps active on an existing custom job"
          (is (=? {:active false :built_in_type nil} (import! custom-id true)))
          (t2/update! (t2/table-name :model/TransformJob) :id custom-id {:active true})
          (is (=? {:active true :built_in_type nil} (import! custom-id false))))
        (testing "an import inserts a job with the column default for active"
          (let [extracted (assoc (ts/extract-one "TransformJob" custom-id) :active false)]
            (t2/delete! :model/TransformJob :id custom-id)
            (serdes.load/load-metabase! (ts/ingestion-in-memory [extracted]))
            (is (=? {:active true}
                    (t2/select-one [:model/TransformJob :active] :entity_id (:entity_id extracted))))
            (t2/delete! :model/TransformJob :entity_id (:entity_id extracted))))))))

(deftest import-of-non-string-workspace-schema-keeps-workspace-instance-api-working-test
  (testing "after an import that carries a non-string database-workspace-schema, GET /api/ee/workspace-instance/current
            still answers in workspace mode"
    (mt/with-premium-features #{:workspaces :serialization}
      (mt/with-temp [:model/Database {db-id :id} {:engine :postgres :settings {:database-workspace-schema "ws_src"}}]
        (try
          (let [extracted      (assoc-in (ts/extract-one "Database" db-id) [:settings :database-workspace-schema] 42)
                current-status #(:status (mt/user-http-request-full-response
                                          :crowberto :get "ee/workspace-instance/current"))]
            (ws.settings/workspaces-enabled! true)
            (testing "control: before the import"
              (is (= 200 (current-status))))
            (serdes.load/load-metabase! (ts/ingestion-in-memory [extracted]))
            (is (= 200 (current-status)))
            (is (= "ws_src" (get-in (t2/select-one :model/Database :id db-id) [:settings :database-workspace-schema]))))
          (finally
            (ws/clear-instance-workspace!)))))))

(deftest import-sets-a-setting-that-is-not-exported-test
  (testing "an import sets a setting that is not exported, other than workspaces-enabled"
    (mt/with-temporary-setting-values [admin-email "before@example.com"]
      (is (false? (setting/export? :admin-email)))
      (serdes.load/load-metabase!
       (ts/ingestion-in-memory [{:serdes/meta [{:model "Setting"}] :key "admin-email" :value "after@example.com"}]))
      (is (= "after@example.com" (setting/get :admin-email))))))

(deftest import-does-not-set-workspaces-enabled-test
  (testing "an import does not set workspaces-enabled"
    (mt/with-premium-features #{:workspaces :serialization}
      (mt/with-temp [:model/Database {db-id :id} {:engine :postgres}]
        ;; The settings code also resolves a key by its kebab-case form, so the underscore key names the same setting.
        (doseq [setting-key ["workspaces-enabled" "workspaces_enabled"]]
          (testing (str "under the key " setting-key)
            (let [import! (fn [value]
                            (serdes.load/load-metabase!
                             (ts/ingestion-in-memory [{:serdes/meta [{:model "Setting"}] :key setting-key :value value}])))]
              (try
                (testing "false over a stored true leaves workspace mode on and keeps the remap rows"
                  (ws.settings/workspaces-enabled! true)
                  (t2/insert! :model/TableRemapping {:database_id db-id :from_db "" :from_schema "public" :from_table_name "t"
                                                     :to_db "" :to_schema "ws" :to_table_name "public__t"})
                  (import! "false")
                  (is (true? (ws/workspace-mode?)))
                  (is (t2/exists? :model/TableRemapping :database_id db-id)))
                (testing "true over a stored false leaves workspace mode off"
                  (ws/clear-instance-workspace!)
                  (import! "true")
                  (is (false? (ws/workspace-mode?))))
                (finally
                  (ws/clear-instance-workspace!))))))))))

(deftest import-changing-workspace-schema-leaves-no-remap-row-to-another-schema-test
  (testing "an import does not change a database's database-workspace-schema, so no remap row points at another schema"
    (mt/with-premium-features #{:workspaces :serialization}
      (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                  :settings {:database-workspace-schema "ws_src"
                                                             :database-enable-actions   true}}]
        (try
          (t2/insert! :model/TableRemapping {:database_id db-id :from_db "" :from_schema "public" :from_table_name "t"
                                             :to_db "" :to_schema "ws_src" :to_table_name "public__t"})
          (testing "an export leaves the workspace schema out, and keeps the other settings"
            (is (= {:database-enable-actions true} (:settings (ts/extract-one "Database" db-id)))))
          (serdes.load/load-metabase!
           (ts/ingestion-in-memory [(assoc-in (ts/extract-one "Database" db-id)
                                              [:settings :database-workspace-schema] "ws_changed")]))
          (let [settings (t2/select-one-fn :settings :model/Database :id db-id)]
            (is (= {:database-workspace-schema "ws_src" :database-enable-actions true} settings))
            (is (every? #{(:database-workspace-schema settings)}
                        (t2/select-fn-vec :to_schema :model/TableRemapping :database_id db-id))))
          (finally
            (t2/delete! :model/TableRemapping :database_id db-id)))))))

(deftest database-with-undecryptable-settings-round-trips-test
  (testing "settings the model cannot decrypt are their ciphertext string, which an export and an import pass through"
    (mt/with-temp [:model/Database {db-id :id} {:engine :postgres}]
      ;; what the column holds when it was encrypted with a key this instance does not have
      (t2/update! (t2/table-name :model/Database) :id db-id {:settings "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="})
      (let [ciphertext (t2/select-one-fn :settings :model/Database :id db-id)
            extracted  (ts/extract-one "Database" db-id)]
        (is (string? ciphertext))
        (is (= ciphertext (:settings extracted)))
        (serdes.load/load-metabase! (ts/ingestion-in-memory [extracted]))
        (is (= ciphertext (t2/select-one-fn :settings :model/Database :id db-id)))
        (testing "an import of map settings over a Database whose settings cannot be decrypted"
          (t2/update! (t2/table-name :model/Database) :id db-id {:settings ciphertext})
          (serdes.load/load-metabase!
           (ts/ingestion-in-memory [(assoc extracted :settings {:database-enable-actions false})]))
          (is (= {:database-enable-actions false} (t2/select-one-fn :settings :model/Database :id db-id))))))))

(deftest database-settings-import-matches-schema-normalization-test
  (testing "exported settings read back from YAML import as the `:settings` schema of an external Database normalizes them"
    (let [settings {:auto-cruft-columns      ["^tmp_" "_bak$"]
                    :auto-cruft-tables       ["^scratch"]
                    :database-enable-actions true
                    :json-unfolding          false}]
      (mt/with-temp [:model/Database {db-id :id} {:engine :postgres :settings settings}]
        (ts/with-random-dump-dir [dump-dir "serdesv2-"]
          (serdes.storage/store! [(ts/extract-one "Database" db-id)] (serdes.storage.files/file-writer dump-dir))
          (t2/update! :model/Database :id db-id {:settings {:database-enable-actions false}})
          (let [ingestion (serdes.ingest/ingest-yaml dump-dir)
                ingested  (first (serdes.ingest/ingest-many ingestion (vec (serdes.ingest/ingest-list ingestion))))
                expected  (:settings (lib/normalize ::warehouses.schema/external-database
                                                    (dissoc ingested :serdes/meta)))]
            (is (= settings expected))
            (serdes.load/load-metabase! (serdes.ingest/ingest-yaml dump-dir))
            (is (= expected (t2/select-one-fn :settings :model/Database :id db-id)))))))))
