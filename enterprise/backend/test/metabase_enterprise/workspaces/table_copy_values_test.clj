(ns metabase-enterprise.workspaces.table-copy-values-test
  "What Metabase stores of the values in a table, such as list values and cached results, while a workspace has a copy
  of the table: whoever reads the copy gets the copy's values, and those of the table again once there is no copy."
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase-enterprise.workspaces.table-copy-test-util :as copy.tu]
   [metabase.events.core :as events]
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
   [metabase.warehouse-schema.models.table-workspace-copy :as table-workspace-copy]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(use-fixtures :each
  (fn [thunk]
    (mt/with-premium-features #{:workspaces}
      (thunk))))

(def ^:private warehouse
  ["CREATE TABLE PUBLIC.PEOPLE (ID INT PRIMARY KEY, CITY VARCHAR(20))"
   "INSERT INTO PUBLIC.PEOPLE VALUES (1, 'Oslo'), (2, 'Rome')"
   "CREATE TABLE PUBLIC.ORDERS (ID INT PRIMARY KEY, STATUS VARCHAR(20),
                                PERSON_ID INT REFERENCES PUBLIC.PEOPLE (ID))"
   "INSERT INTO PUBLIC.ORDERS VALUES (1, 'production', 1), (2, 'production', 2)"
   "CREATE SCHEMA WS"
   "CREATE TABLE WS.PUBLIC__ORDERS (ID INT, STATUS VARCHAR(20), PERSON_ID INT)"
   "INSERT INTO WS.PUBLIC__ORDERS VALUES (1, 'copy', 1)"])

(defn- do-with-orders!
  "Call `f` with a Database of [[warehouse]], synced, and the ids of its Fields, STATUS and CITY having lists, with no
  copy recorded yet."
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
       (f database fields)))))

(defn- copy-orders! [database]
  (copy.tu/remap! database "ORDERS")
  (copy.tu/record-copy! database "ORDERS"))

(defn- forget-copy!
  "What the delete of a workspace does."
  [database]
  (t2/delete! :model/TableRemapping :database_id (:id database))
  (table-workspace-copy/delete-copies-of-databases! [(:id database)]))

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
     (testing "another worktree, which reads the same copy, gets the same values"
       (worktree.tu/with-worktree [worktree-id]
         (is (= ["copy"] (mapv first (:values (mt/user-http-request
                                               :crowberto :get 200 (format "field/%d/values" status)
                                               (worktree.tu/worktree-request-options worktree-id))))))))
     (testing "after another run the list has the new values"
       (copy.tu/exec! (:details database) "UPDATE WS.PUBLIC__ORDERS SET STATUS = 'run 2'")
       (copy.tu/record-copy! database "ORDERS")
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
                         [#(copy-orders! database) #(copy.tu/record-copy! database "ORDERS") #(forget-copy! database)])]
       (is (some? status))
       (testing "cached results are found again only while the copies are the same"
         (is (= 3 (count (set keys))))
         (is (= (first keys) (last keys))))
       (testing "the copies of one Database do not change the key of a query on another"
         (copy-orders! database)
         (is (= other (vec (#'cache/cache-key (native (mt/id)))))))))))

(deftest statement-counts-do-not-grow-with-the-copied-tables-test
  (testing "the list values of Fields of many copied Tables take as many reads of the copy records as those of few"
    (do-with-orders!
     (fn [database _fields]
       (copy-orders! database)
       (let [table-ids (t2/insert-returning-pks! :model/Table (for [i (range 6)]
                                                                {:db_id (:id database) :name (str "T" i) :active true}))
             count-for #(copy.tu/statement-count (fn [] (table-workspace-copy/read-copy-ids (vec (take % table-ids)))))]
         (table-workspace-copy/replace-table-copies! (mapv #(hash-map :table_id %, :fields []) table-ids))
         (is (= 6 (count (table-workspace-copy/read-copy-ids (vec table-ids)))))
         (is (= (count-for 2) (count-for 6))))))))

(deftest a-field-found-by-name-test
  (testing "a reference to a Field names the stored Field, whatever the copy calls it, and reads the values of the copy"
    (copy.tu/do-with-copied-table!
     ["CREATE TABLE PUBLIC.ORDERS (\"Total\" VARCHAR(9))"
      "CREATE SCHEMA WS"
      "CREATE TABLE WS.PUBLIC__ORDERS (\"TOTAL\" INT)"]
     "ORDERS"
     (fn [database table-id]
       (let [field-id  (t2/select-one-pk :model/Field :table_id table-id)
             field-ref [(:name database) "PUBLIC" "ORDERS" "Total"]]
         (is (= "TOTAL" (t2/select-one-fn :name :model/Field :id field-id)))
         (is (=? {field-ref {:id field-id, :base_type :type/Integer}}
                 (protocol.app-db/field-rows-by-refs #{field-ref} [:id :base_type])))
         (is (=? {field-ref {:id field-id, :name "Total"}}
                 (protocol.app-db/field-rows-by-refs #{field-ref} [:id :name]))))))))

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
             complete! #(mt/with-temp [:model/Transform {transform-id :id} {}]
                          (events/publish-event! :event/transform-run-complete
                                                 {:object {:db-id         (:id database)
                                                           :transform-id  transform-id
                                                           :table-id      orders-id
                                                           :output-schema "PUBLIC"
                                                           :output-table  "ORDERS"}}))]
         (testing "a run that wrote the table itself marks nothing: the sync of the table does"
           (is (= [#{} #{}] (pending complete!))))
         (copy-orders! database)
         (testing "a run that wrote a copy marks the Cards that read the Table"
           (is (= [#{} #{:analysis :columns}] (pending complete!))))
         (testing "so does the delete of the copies, after which they read the table again"
           (is (= [#{} #{:analysis :columns}] (pending #(forget-copy! database))))))))))
