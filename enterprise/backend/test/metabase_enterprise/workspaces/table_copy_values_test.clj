(ns metabase-enterprise.workspaces.table-copy-values-test
  "What Metabase stores of the values in a table, such as list values and cached results, while a workspace has a copy
  of the table: whoever reads the copy gets the copy's values, and those of the table again once there is no copy."
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase-enterprise.workspaces.table-copy :as ws.table-copy]
   [metabase-enterprise.workspaces.table-copy-test-util :as copy.tu]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase-enterprise.workspaces.test-util :as workspaces.tu]
   [metabase.app-db.core :as mdb]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.parameters.chain-filter :as chain-filter]
   [metabase.parameters.field-values :as params.field-values]
   [metabase.query-processor.middleware.cache :as cache]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.serialization.protocol.app-db :as protocol.app-db]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(use-fixtures :each
  (fn [thunk]
    (mt/with-premium-features #{:workspaces}
      ;; the default worktree follows remappings only in workspace mode
      (workspaces.tu/with-workspace-mode
        (thunk)))))

(def ^:private warehouse
  ["CREATE TABLE PUBLIC.PEOPLE (ID INT PRIMARY KEY, CITY VARCHAR(20))"
   "INSERT INTO PUBLIC.PEOPLE VALUES (1, 'Oslo'), (2, 'Rome')"
   "CREATE TABLE PUBLIC.ORDERS (ID INT PRIMARY KEY, STATUS VARCHAR(20),
                                PERSON_ID INT REFERENCES PUBLIC.PEOPLE (ID))"
   "INSERT INTO PUBLIC.ORDERS VALUES (1, 'production', 1), (2, 'production', 2)"
   "CREATE SCHEMA \"mb__isolation_ws\""
   "CREATE TABLE \"mb__isolation_ws\".PUBLIC__ORDERS (ID INT, STATUS VARCHAR(20), PERSON_ID INT)"
   "INSERT INTO \"mb__isolation_ws\".PUBLIC__ORDERS VALUES (1, 'copy', 1)"])

(defn- do-with-orders!
  "Call `f` with a Database of [[warehouse]], synced, and the ids of its Fields, STATUS and CITY having lists, with no
  copy linked yet, in workspace mode, in which a request of a user runs in the default worktree, which has the copies
  of these tests."
  [f]
  (copy.tu/do-with-warehouse!
   warehouse
   (fn [database]
     (sync/sync-database! (:id database))
     (let [field-id (fn [table-name field-name]
                      (t2/select-one-pk :model/Field
                                        :table_id (t2/select-one-pk :model/Table :db_id (:id database) :name table-name)
                                        :name field-name))
           fields   {:status    (field-id "ORDERS" "STATUS")
                     :person-id (field-id "ORDERS" "PERSON_ID")
                     :city      (field-id "PEOPLE" "CITY")}]
       (t2/update! :model/Field :id [:in [(:status fields) (:city fields)]] {:has_field_values :list})
       (t2/delete! :model/FieldValues :field_id [:in (vals fields)])
       (mt/with-temp-env-var-value! [mb-workspaces-enabled "true"]
         (f database fields))))))

(defn- copy-orders! [database]
  (copy.tu/remap! database "ORDERS")
  (copy.tu/sync-copy! database "ORDERS"))

(defn- forget-copy!
  "What the delete of a workspace does."
  [database]
  (ws.table-remapping/clear-mappings-for-db! (:id database)))

(defn- listed-values [field-id]
  (mapv first (:values (mt/user-http-request :crowberto :get 200 (format "field/%d/values" field-id)))))

(defn- linked-values
  "The values of the Field with `field-id` that a linked filter offers when the Field with `constraint-field-id` is
  `value`."
  [field-id constraint-field-id value]
  (mt/with-current-user (mt/user->id :crowberto)
    (mapv first (:values (chain-filter/chain-filter field-id
                                                    [{:field-id constraint-field-id, :op :=, :value value}])))))

(defn- full-values
  "The values that the full FieldValues of the Field with `field-id` hold."
  [field-id]
  (t2/select-one-fn :values :model/FieldValues :field_id field-id :type :full))

(deftest list-values-of-a-copied-table-test
  (do-with-orders!
   (fn [database {:keys [status city]}]
     (testing "premise: with no copy the list has production's values"
       (is (= ["production"] (listed-values status))))
     (copy-orders! database)
     (testing "with a copy the list has the copy's values, and production's stay stored"
       (is (= ["copy"] (listed-values status)))
       (is (= ["production"] (full-values status))))
     (testing "the Fields of a dashboard, read together, get the same values"
       (mt/with-current-user (mt/user->id :crowberto)
         (let [expected {status ["copy"], city ["Oslo" "Rome"]}
               fields   (t2/select :model/Field :id [:in [status city]])]
           (is (= expected
                  (update-vals (params.field-values/get-or-create-field-values-by-field-id! fields) :values)
                  (update-vals (params.field-values/field-id->field-values-for-current-user [status city]) :values))))))
     (testing "a table with no copy has the one list"
       (is (= ["Oslo" "Rome"] (listed-values city)))
       (is (= [:full] (t2/select-fn-vec :type :model/FieldValues :field_id city))))
     (testing "another worktree, which has no copy, gets production's values"
       (worktree.tu/with-worktree [worktree-id]
         (is (= ["production"] (mapv first (:values (mt/user-http-request
                                                     :crowberto :get 200 (format "field/%d/values" status)
                                                     (worktree.tu/worktree-request-options worktree-id))))))))
     (testing "after another run the list has the new values"
       (copy.tu/exec! (:details database) "UPDATE \"mb__isolation_ws\".PUBLIC__ORDERS SET STATUS = 'run 2'")
       (copy.tu/sync-copy! database "ORDERS")
       (is (= ["run 2"] (listed-values status))))
     (testing "once the copy is gone the list has production's values again"
       (forget-copy! database)
       (is (= ["production"] (listed-values status)))))))

(deftest linked-filter-values-of-a-copied-table-test
  (do-with-orders!
   (fn [database {:keys [status person-id city]}]
     (let [values-read (fn []
                         {:field-in-copied-table      (linked-values status person-id 1)
                          :constraint-in-copied-table (linked-values city status "copy")})]
       (is (= {:field-in-copied-table ["production"], :constraint-in-copied-table []} (values-read)))
       (copy-orders! database)
       (is (= {:field-in-copied-table ["copy"], :constraint-in-copied-table ["Oslo"]} (values-read)))
       (forget-copy! database)
       (is (= {:field-in-copied-table ["production"], :constraint-in-copied-table []} (values-read)))))))

(deftest display-values-of-a-copied-field-test
  (testing "the values of a copy have the display values that a person set"
    (do-with-orders!
     (fn [database {:keys [status]}]
       (mt/with-temp [:model/Dimension   _ {:field_id status :type :internal :name "Status"}
                      :model/FieldValues _ {:field_id              status
                                            :type                  :full
                                            :values                ["production" "copy"]
                                            :human_readable_values ["Production" "The copy"]}]
         (copy-orders! database)
         (is (= [["copy" "The copy"]]
                (:values (mt/user-http-request :crowberto :get 200 (format "field/%d/values" status))))))))))

(deftest cache-key-test
  (do-with-orders!
   (fn [database {:keys [status]}]
     (let [native #(lib/native-query (lib-be/application-database-metadata-provider %) "SELECT 1")
           query  (native (:id database))
           key    #(vec (#'cache/cache-key query))
           other  (vec (#'cache/cache-key (native (mt/id))))
           keys  (reduce (fn [ks change!] (change!) (conj ks (key)))
                         [(key)]
                         [#(copy-orders! database) #(copy.tu/sync-copy! database "ORDERS") #(forget-copy! database)])]
       (is (some? status))
       (testing "cached results are found again only while the copies are the same"
         (is (= 3 (count (set keys))))
         (is (= (first keys) (last keys))))
       (testing "the copies of one Database do not change the key of a query on another"
         (copy-orders! database)
         (is (= other (vec (#'cache/cache-key (native (mt/id)))))))))))

(deftest statement-counts-do-not-grow-with-the-copied-fields-test
  (testing "the Fields of many copied Tables take as many reads of their copies as those of few"
    (copy.tu/do-with-warehouse!
     ["CREATE SCHEMA \"mb__isolation_ws\""]
     (fn [database]
       (let [tables    (fn [schema]
                         (t2/insert-returning-pks! :model/Table (for [i (range 6)]
                                                                  {:db_id (:id database) :schema schema
                                                                   :name (str "T" i) :active true})))
             fields    (fn [table-ids]
                         (t2/insert-returning-pks! :model/Field (for [table-id table-ids]
                                                                  {:table_id table-id :name "A" :base_type :type/Text
                                                                   :database_type "VARCHAR"})))
             targets   (tables "PUBLIC")
             copies    (tables "mb__isolation_ws")
             field-ids (fields targets)
             copy-ids  (fields copies)
             lacking   (t2/insert-returning-pk! :model/Field {:table_id (first targets) :name "B" :base_type :type/Text
                                                              :database_type "VARCHAR"})
             count-for #(copy.tu/statement-count (fn [] (ws.table-copy/copy-field-ids (set (take % field-ids)))))]
         (table-remapping/link-table-remappings!
          (mapv (fn [i target copy]
                  {:id            (t2/insert-returning-pk! :model/TableRemapping
                                                           {:database_id     (:id database)
                                                            :from_schema     "PUBLIC", :from_table_name (str "T" i)
                                                            :to_schema       "mb__isolation_ws", :to_table_name (str "T" i)})
                   :from_table_id target
                   :to_table_id   copy})
                (range) targets copies))
         (is (= (zipmap field-ids copy-ids) (ws.table-copy/copy-field-ids (set field-ids))))
         (testing "a Field of a copy, which no reader gets, shows no other Field"
           (is (= {} (ws.table-copy/copy-field-ids (set copy-ids)))))
         (testing "neither does a Field whose column the copy lacks"
           (is (= {} (ws.table-copy/copy-field-ids #{lacking}))))
         (is (= (count-for 2) (count-for 6))))))))

(deftest a-field-found-by-name-test
  (testing "a reference to a Field of a table names the stored Field, and reads what the copy has of it"
    (copy.tu/do-with-copied-table!
     ["CREATE TABLE PUBLIC.ORDERS (TOTAL VARCHAR(9))"
      "CREATE SCHEMA \"mb__isolation_ws\""
      "CREATE TABLE \"mb__isolation_ws\".PUBLIC__ORDERS (TOTAL INT, EXTRA INT)"]
     "ORDERS"
     (fn [database table-id]
       (let [field-id   (t2/select-one-pk :model/Field :table_id table-id :name "TOTAL")
             field-ref  [(:name database) "PUBLIC" "ORDERS" "TOTAL"]
             extra-ref  [(:name database) "PUBLIC" "ORDERS" "EXTRA"]
             copy-ref   [(:name database) "mb__isolation_ws" "PUBLIC__ORDERS" "TOTAL"]]
         (testing "and not the Field of the copy, whose Table has the same schema and name"
           (is (= {field-ref {:id field-id, :base_type :type/Integer}}
                  (update-vals (protocol.app-db/field-rows-by-refs #{field-ref} [:id :base_type])
                               #(select-keys % [:id :base_type])))))
         (testing "a column that only the copy has is the stored Field of the table"
           (is (=? {extra-ref {:id (mdb/with-stored-rows-scope
                                     (t2/select-one-pk :model/Field :table_id table-id :name "EXTRA"))}}
                   (protocol.app-db/field-rows-by-refs #{extra-ref} [:id]))))
         (testing "the copy is no table of its own to a reader"
           (is (= {} (protocol.app-db/field-rows-by-refs #{copy-ref} [:id])))))))))

(defn- pending-jobs
  "The jobs that are to process the Card with `card-id`: `:analysis`, which finds its errors, and `:columns`, which
  derives its result metadata."
  [card-id]
  (cond-> #{}
    (deps.test/analysis-finding-pending? :card card-id) (conj :analysis)
    (deps.test/result-metadata-pending? card-id)        (conj :columns)))

(deftest a-changed-copy-marks-the-cards-that-read-it-test
  (mt/with-additional-premium-features #{:dependencies}
    (do-with-orders!
     (fn [database _fields]
       (let [orders-id (t2/select-one-pk :model/Table :db_id (:id database) :name "ORDERS")
             pending   (fn [change!]
                         (let [mp (lib-be/application-database-metadata-provider (:id database))]
                           (mt/with-temp [:model/Card {card-id :id}
                                          {:dataset_query (lib/query mp (lib.metadata/table mp orders-id))}]
                             (t2/insert! :model/Dependency {:from_entity_type :card  :from_entity_id card-id
                                                            :to_entity_type   :table :to_entity_id   orders-id})
                             (deps.test/record-analysis-finding-processed! :card card-id)
                             (deps.test/record-result-metadata-processed! card-id)
                             (let [before (pending-jobs card-id)]
                               (change!)
                               [before (pending-jobs card-id)]))))
             unlinked  #(copy.tu/remap! database "PEOPLE")]
         (testing "a remapping that is not linked marks nothing: readers read the table"
           (is (= [#{} #{}] (pending unlinked)))
           (is (= [#{} #{}] (pending #(forget-copy! database)))))
         (testing "a run that links a copy marks the Cards that read the Table"
           (is (= [#{} #{:analysis :columns}] (pending #(copy-orders! database)))))
         (testing "so does a later run, which may have changed the columns of the copy"
           (is (= [#{} #{:analysis :columns}] (pending #(copy.tu/sync-copy! database "ORDERS")))))
         (testing "so does the delete of the remapping, after which they read the table again"
           (is (= [#{} #{:analysis :columns}] (pending #(forget-copy! database))))))))))
