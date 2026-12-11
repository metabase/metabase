(ns metabase-enterprise.workspaces.worktree-field-values-test
  "The list values of the Fields of a table that a remote sync worktree has a copy of: the worktree gets the copy's
  values, and no other worktree does."
  (:require
   [clojure.set :as set]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.worktree-test-util :as ws.worktree.tu]
   [metabase.app-db.core :as mdb]
   [metabase.parameters.chain-filter :as chain-filter]
   [metabase.parameters.field-values :as params.field-values]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.sync.core :as sync]
   [metabase.sync.fetch-metadata :as fetch-metadata]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.core :as transforms.core]
   [metabase.util :as u]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(def ^:private warehouse
  "Two canonical tables, and a copy of ORDERS with other values in each of two workspace schemas."
  (into ["CREATE TABLE PUBLIC.PEOPLE (ID INT PRIMARY KEY, CITY VARCHAR(20))"
         "INSERT INTO PUBLIC.PEOPLE VALUES (1, 'Oslo'), (2, 'Rome')"
         "CREATE TABLE PUBLIC.ORDERS (ID INT PRIMARY KEY, STATUS VARCHAR(20), PERSON_ID INT REFERENCES PUBLIC.PEOPLE (ID))"
         "INSERT INTO PUBLIC.ORDERS VALUES (1, 'production', 1), (2, 'production', 2)"]
        (mapcat (fn [[schema status person-id]]
                  [(format "CREATE SCHEMA %s" schema)
                   (format "CREATE TABLE %s.PUBLIC__ORDERS (ID INT, STATUS VARCHAR(20), PERSON_ID INT)" schema)
                   (format "INSERT INTO %s.PUBLIC__ORDERS VALUES (1, '%s', %d)" schema status person-id)]))
        [["WS_A" "copy a" 1] ["WS_B" "copy b" 2]]))

(defn- do-with-orders!
  "Call `f` with a Database of [[warehouse]], synced, and the ids of its Fields by name, STATUS and CITY having lists."
  [f]
  (mt/with-premium-features #{:workspaces :transforms-basic}
    (ws.worktree.tu/do-with-warehouse!
     warehouse
     (fn [database]
       (sync/sync-database! (:id database))
       (let [table-ids (t2/select-pks-vec :model/Table :db_id (:id database))
             field-ids (into {} (map (fn [table-id]
                                       [(t2/select-one-fn :name :model/Table :id table-id)
                                        (t2/select-fn->pk :name :model/Field :table_id table-id)]))
                             table-ids)
             fields    {:status    (get-in field-ids ["ORDERS" "STATUS"])
                        :person-id (get-in field-ids ["ORDERS" "PERSON_ID"])
                        :city      (get-in field-ids ["PEOPLE" "CITY"])}]
         (t2/update! :model/Field :id [:in [(:status fields) (:city fields)]] {:has_field_values :list})
         (t2/delete! :model/FieldValues :field_id [:in (vals fields)])
         (f database fields))))))

(defn- table-id [database table-name]
  (t2/select-one-pk :model/Table :db_id (:id database) :name table-name))

(defn- copy-orders!
  "Give the worktree with `worktree-id` a workspace with the output schema `schema` and its copy of ORDERS."
  [worktree-id database schema]
  (ws.worktree.tu/own-workspace! worktree-id database schema)
  (ws.worktree.tu/remap! worktree-id database schema "ORDERS")
  (ws.worktree.tu/record-copy! worktree-id database "ORDERS"))

(defn- request
  "The response of an admin's request in the worktree with `worktree-id`."
  [worktree-id method status url & [body]]
  (let [opts (worktree.tu/worktree-request-options worktree-id)]
    (if body
      (mt/user-http-request :crowberto method status url opts body)
      (mt/user-http-request :crowberto method status url opts))))

(defn- listed-values
  "The list values of the Field with `field-id` that the API gives in the worktree with `worktree-id`."
  [worktree-id field-id]
  (mapv first (:values (request worktree-id :get 200 (format "field/%d/values" field-id)))))

(defn- linked-values
  "The values of the Field with `field-id` that a linked filter offers, in the worktree with `worktree-id`, when the
  Field with `constraint-field-id` is `value`."
  [worktree-id field-id constraint-field-id value]
  (mdb/with-worktree-scope worktree-id
    (mt/with-current-user (mt/user->id :crowberto)
      (mapv first (:values (chain-filter/chain-filter field-id [{:field-id constraint-field-id
                                                                 :op       :=
                                                                 :value    value}]))))))

(defn- shared-values
  "The values that the full FieldValues of the Field with `field-id`, which every worktree reads, hold."
  [field-id]
  (t2/select-one-fn :values :model/FieldValues :field_id field-id :type :full))

(deftest a-worktree-session-writes-no-shared-rows-test
  (testing "work in a worktree on a table it has a copy of changes no app DB row that another worktree reads"
    (do-with-orders!
     (fn [database {:keys [status person-id city]}]
       (worktree.tu/with-worktree [worktree-id]
         (copy-orders! worktree-id database "WS_A")
         (let [orders-id (table-id database "ORDERS")]
           (ws.worktree.tu/do-with-unexpected-shared-writes
            (fn [unexpected-writes]
              (doseq [[step thunk]
                      [["a query"
                        #(request worktree-id :post 202 "dataset"
                                  {:database (:id database), :type :query, :query {:source-table orders-id}})]
                       ["list values"
                        #(listed-values worktree-id status)]
                       ["a linked filter of the copied table"
                        #(linked-values worktree-id status person-id 1)]
                       ["a linked filter of another table through the copied one"
                        #(linked-values worktree-id city status "copy a")]
                       ["search"
                        #(request worktree-id :get 200 "search?q=orders")]
                       ["the record of a run"
                        #(ws.worktree.tu/record-copy! worktree-id database "ORDERS")]
                       ["an edit of a Field"
                        #(request worktree-id :put 200 (str "field/" status) {:display_name "Order status"})]
                       ["an edit of a Table"
                        #(request worktree-id :put 200 (str "table/" orders-id) {:display_name "My orders"})]]]
                (testing step
                  (let [before (unexpected-writes)]
                    (thunk)
                    (is (= #{} (set/difference (unexpected-writes) before))))))))))))))

(deftest list-values-of-a-copied-table-test
  (testing "the list values of a table that worktrees have copies of"
    (do-with-orders!
     (fn [database {:keys [status city]}]
       (worktree.tu/with-worktree [a-id]
         (worktree.tu/with-worktree [b-id]
           (copy-orders! a-id database "WS_A")
           (copy-orders! b-id database "WS_B")
           (testing "a worktree that asks first gets its copy's values, and stores none for the other worktrees"
             (is (= ["copy a"] (listed-values a-id status)))
             (is (nil? (shared-values status))))
           (testing "another worktree and the default one get their own"
             (is (= ["copy b"] (listed-values b-id status)))
             (is (= ["production"] (listed-values mdb/default-worktree-id status)))
             (is (= ["production"] (shared-values status))))
           (testing "a worktree that asks after the default one still gets its copy's values"
             (is (= ["copy a"] (listed-values a-id status)))
             (is (= ["copy b"] (listed-values b-id status)))
             (is (= ["production"] (shared-values status))))
           (testing "the Fields of a dashboard, read together, get the same values"
             (let [fields         (t2/select :model/Field :id [:in [status city]])
                   values-by-name #(mdb/with-worktree-scope %
                                     (mt/with-current-user (mt/user->id :crowberto)
                                       [(update-vals (params.field-values/get-or-create-field-values-by-field-id! fields)
                                                     :values)
                                        (update-vals (params.field-values/field-id->field-values-for-current-user
                                                      [status city])
                                                     :values)]))]
               (is (= (repeat 2 {status ["copy a"], city ["Oslo" "Rome"]}) (values-by-name a-id)))
               (is (= (repeat 2 {status ["production"], city ["Oslo" "Rome"]})
                      (values-by-name mdb/default-worktree-id)))))
           (testing "a table that no worktree copied has one list, which every worktree reads"
             (is (= ["Oslo" "Rome"] (listed-values a-id city)))
             (is (= [:full] (t2/select-fn-vec :type :model/FieldValues :field_id city))))
           (testing "after another run in a worktree, that worktree gets the new values"
             (ws.worktree.tu/exec! (:details database) "UPDATE WS_A.PUBLIC__ORDERS SET STATUS = 'copy a, run 2'")
             (ws.worktree.tu/record-copy! a-id database "ORDERS")
             (is (= ["copy a, run 2"] (listed-values a-id status)))
             (is (= ["copy b"] (listed-values b-id status))))))))))

(deftest list-values-before-the-copy-is-recorded-test
  (testing "a worktree reads its copy from the moment the remapping is there, so its values are its own before, and
            without, a record of the copy"
    (do-with-orders!
     (fn [database {:keys [status]}]
       (worktree.tu/with-worktree [worktree-id]
         (ws.worktree.tu/own-workspace! worktree-id database "WS_A")
         (testing "with no remapping it reads the production table, and shares its values"
           (is (= ["production"] (listed-values worktree-id status)))
           (is (= ["production"] (shared-values status))))
         (ws.worktree.tu/remap! worktree-id database "WS_A" "ORDERS")
         (is (= ["copy a"] (listed-values worktree-id status)))
         (is (= ["production"] (shared-values status))))))))

(deftest linked-filter-values-of-a-copied-table-test
  (testing "the values of a linked filter whose query reads a table that worktrees have copies of"
    (do-with-orders!
     (fn [database {:keys [status person-id city]}]
       (worktree.tu/with-worktree [a-id]
         (worktree.tu/with-worktree [b-id]
           (copy-orders! a-id database "WS_A")
           (copy-orders! b-id database "WS_B")
           (testing "the copied table has the Field"
             (is (= ["copy a"] (linked-values a-id status person-id 1)))
             (is (= [] (linked-values b-id status person-id 1)))
             (is (= ["production"] (linked-values mdb/default-worktree-id status person-id 1))))
           (testing "the copied table has only the constraint"
             (is (= ["Oslo"] (linked-values a-id city status "copy a")))
             (is (= [] (linked-values b-id city status "copy a")))
             (is (= [] (linked-values mdb/default-worktree-id city status "copy a"))))))))))

(deftest list-values-with-display-values-test
  (testing "a worktree's values of its copy have the display values that a person set in the default worktree"
    (do-with-orders!
     (fn [database {:keys [status]}]
       (mt/with-temp [:model/Dimension _ {:field_id status :type :internal :name "Status"}
                      :model/FieldValues _ {:field_id              status
                                            :type                  :full
                                            :values                ["production" "copy a"]
                                            :human_readable_values ["Production" "Copy of A"]}]
         (worktree.tu/with-worktree [worktree-id]
           (copy-orders! worktree-id database "WS_A")
           (is (= [["copy a" "Copy of A"]]
                  (:values (request worktree-id :get 200 (format "field/%d/values" status)))))))))))

(defn- do-with-regions!
  "Call `f` with a synced Database whose `PUBLIC.REGIONS`, and the copy of it in the schema WS_A, give the login WIDE
  one row more than the Database's own login, the Database with the login WIDE, and the ids of the Fields NAME and
  KIND."
  [f]
  (mt/with-premium-features #{:workspaces :transforms-basic}
    (ws.worktree.tu/do-with-warehouse!
     ["CREATE USER WIDE PASSWORD 'wide' ADMIN"
      "CREATE SCHEMA WS_A"
      "CREATE TABLE WS_A.ALL_REGIONS (NAME VARCHAR(20), KIND VARCHAR(20))"
      "INSERT INTO WS_A.ALL_REGIONS VALUES ('everyone', 'region'), ('wide login only', 'region')"
      "CREATE VIEW PUBLIC.REGIONS AS
       SELECT NAME, KIND FROM WS_A.ALL_REGIONS WHERE NAME = 'everyone' OR CURRENT_USER = 'WIDE'"
      "CREATE VIEW WS_A.PUBLIC__REGIONS AS SELECT NAME, KIND FROM PUBLIC.REGIONS"]
     (fn [database]
       (sync/sync-database! (:id database))
       (let [field-ids (t2/select-fn->pk :name :model/Field :table_id (table-id database "REGIONS"))
             fields    {:region (get field-ids "NAME"), :kind (get field-ids "KIND")}]
         (t2/update! :model/Field :id [:in (vals fields)] {:has_field_values :list})
         (t2/delete! :model/FieldValues :field_id [:in (vals fields)])
         (f database (update-in database [:details :db] str ";USER=WIDE;PASSWORD=wide") fields))))))

(deftest list-values-of-another-login-stay-in-the-worktree-test
  (testing "a worktree whose login reads more rows of a table that it has no copy of than the Database's login"
    (do-with-regions!
     (fn [_database wide-database {:keys [region kind]}]
       (let [ordinary-values #(mapv first (:values (mt/user-http-request :rasta :get 200
                                                                         (format "field/%d/values" region))))
             forget-values!  #(t2/delete! :model/FieldValues :field_id region)]
         (worktree.tu/with-worktree [worktree-id]
           (ws.worktree.tu/own-workspace! worktree-id wide-database "WS_A")
           (testing "list values"
             (is (= ["everyone"] (ordinary-values)))
             (forget-values!)
             (testing "are those that the Database's login reads, since every worktree reads them"
               (is (= ["everyone"] (listed-values worktree-id region))))
             (testing "a user of the default worktree gets only what the Database's login reads"
               (is (= ["everyone"] (ordinary-values)))))
           (testing "the values of a linked filter"
             (forget-values!)
             (is (= ["everyone"] (linked-values mdb/default-worktree-id region kind "region")))
             (forget-values!)
             (testing "are the worktree's own, and those that its login reads"
               (is (= ["everyone" "wide login only"] (linked-values worktree-id region kind "region"))))
             (testing "the default worktree gets only what the Database's login reads"
               (is (= ["everyone"] (linked-values mdb/default-worktree-id region kind "region")))))))))))

(defn- insert-orders-transform!
  "Insert, in the worktree with `worktree-id`, a Python transform of `database` that writes ORDERS, and return its id."
  [worktree-id database]
  (mdb/with-worktree-scope worktree-id
    (t2/insert-returning-pk! :model/Transform
                             {:name   (str "orders-" (u/generate-nano-id))
                              :source {:type :python :source-tables [] :source-database (:id database) :body "pass"}
                              :target {:type :table :database (:id database) :schema "PUBLIC" :name "ORDERS"}})))

(defn- run-transform!
  "Run the Python transform with `transform-id` in the worktree with `worktree-id`, with the runner replaced by one that
  writes a copy of ORDERS whose only STATUS is `status` into the schema WS_A."
  [worktree-id database transform-id status]
  (with-redefs [transforms-base.i/execute-base!
                (fn [& _]
                  (ws.worktree.tu/exec! (:details database)
                                        "DROP TABLE WS_A.PUBLIC__ORDERS"
                                        "CREATE TABLE WS_A.PUBLIC__ORDERS (ID INT, STATUS VARCHAR(20), PERSON_ID INT)"
                                        (format "INSERT INTO WS_A.PUBLIC__ORDERS VALUES (1, '%s', 1)" status))
                  {:status :succeeded})]
    (mdb/with-worktree-scope worktree-id
      (mt/with-current-user (mt/user->id :crowberto)
        (transforms.core/execute! (t2/select-one :model/Transform :id transform-id)
                                  {:run-method :manual :user-id (mt/user->id :crowberto)})))))

(deftest list-values-after-a-run-that-is-not-described-test
  (testing "the list values of a copy are those of the last run that wrote it"
    (do-with-orders!
     (fn [database {:keys [status]}]
       (mt/with-additional-premium-features #{:transforms-python}
         (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
           (worktree.tu/with-worktree [worktree-id]
             (ws.worktree.tu/own-workspace! worktree-id database "WS_A")
             (let [transform-id (insert-orders-transform! worktree-id database)
                   run!         (partial run-transform! worktree-id database transform-id)]
               (testing "when each run is described"
                 (run! "run 1")
                 (is (= ["run 1"] (listed-values worktree-id status)))
                 (run! "run 2")
                 (is (= ["run 2"] (listed-values worktree-id status))))
               (testing "when the description of the copy fails after the run wrote it"
                 (mt/with-dynamic-fn-redefs [fetch-metadata/table-fields-metadata
                                             (fn [& _] (throw (ex-info "No description" {})))]
                   (is (thrown-with-msg? ExceptionInfo #"No description" (run! "run 3"))))
                 (is (= ["run 3"] (listed-values worktree-id status))))))))))))

(deftest list-values-after-two-runs-that-failed-after-their-write-test
  (testing "the list values of a copy that no run has completed are those of the last run that wrote it"
    (do-with-orders!
     (fn [database {:keys [status]}]
       (mt/with-additional-premium-features #{:transforms-python}
         (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
           (worktree.tu/with-worktree [worktree-id]
             (ws.worktree.tu/own-workspace! worktree-id database "WS_A")
             (let [transform-id (insert-orders-transform! worktree-id database)]
               (mt/with-dynamic-fn-redefs [transforms-base.u/apply-target-indexes!
                                           (fn [_] (throw (ex-info "No index" {})))]
                 (doseq [run ["run 1" "run 2"]]
                   (is (thrown-with-msg? ExceptionInfo #"No index"
                                         (run-transform! worktree-id database transform-id run)))
                   (is (= [run] (listed-values worktree-id status)))))))))))))

(deftest list-values-of-two-worktrees-before-their-copies-are-recorded-test
  (testing "two worktrees that each read a copy with no record yet do not share list values"
    (do-with-orders!
     (fn [database {:keys [status]}]
       (worktree.tu/with-worktree [a-id]
         (worktree.tu/with-worktree [b-id]
           (doseq [[worktree-id schema] {a-id "WS_A" b-id "WS_B"}]
             (ws.worktree.tu/own-workspace! worktree-id database schema)
             (ws.worktree.tu/remap! worktree-id database schema "ORDERS"))
           (is (= ["copy a"] (listed-values a-id status)))
           (is (= ["copy b"] (listed-values b-id status)))))))))

(deftest list-values-through-the-instances-workspace-are-shared-test
  (testing "the default worktree, and a worktree with no workspace of its own, read the instance's copy, and share one
            list of its values"
    (do-with-orders!
     (fn [database {:keys [status]}]
       (try
         (ws/set-instance-workspace! {(:id database) "WS_A"})
         (ws.worktree.tu/remap! mdb/default-worktree-id database "WS_A" "ORDERS")
         (worktree.tu/with-worktree [reader-id]
           (doseq [worktree-id [mdb/default-worktree-id reader-id]]
             (t2/delete! :model/FieldValues :field_id status)
             (is (= ["copy a"] (listed-values worktree-id status)))
             (is (= [:full] (t2/select-fn-vec :type :model/FieldValues :field_id status)))))
         (finally
           (ws/clear-current-workspace!)))))))

(deftest full-field-values-with-display-values-are-refused-in-a-worktree-test
  (do-with-orders!
   (fn [_database {:keys [status]}]
     (worktree.tu/with-worktree [worktree-id]
       (is (thrown-with-msg? ExceptionInfo #"Display values can only be changed in the default worktree"
                             (mdb/with-worktree-scope worktree-id
                               (t2/insert! :model/FieldValues {:field_id              status
                                                               :type                  :full
                                                               :values                ["a"]
                                                               :human_readable_values ["A"]}))))))))
