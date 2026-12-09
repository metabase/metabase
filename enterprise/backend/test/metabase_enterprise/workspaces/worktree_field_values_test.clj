(ns metabase-enterprise.workspaces.worktree-field-values-test
  "The list values of the Fields of a table that a remote sync worktree has a copy of: the worktree gets the copy's
  values, and no other worktree does."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.set :as set]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase-enterprise.workspaces.worktree-test-util :as ws.worktree.tu]
   [metabase.app-db.core :as mdb]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.parameters.chain-filter :as chain-filter]
   [metabase.parameters.field-values :as params.field-values]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- exec!
  "Run the SQL `statements` in the H2 warehouse with connection `details`, each on a plain connection of its own."
  [details & statements]
  (doseq [statement statements]
    (jdbc/execute! {:classname "org.h2.Driver" :subprotocol "h2" :subname (:db details)}
                   [statement]
                   {:transaction? false})))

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
  (let [details {:db (str "mem:wtws_fv_" (u/generate-nano-id) ";DB_CLOSE_DELAY=-1")}]
    (apply exec! details warehouse)
    (try
      (mt/with-premium-features #{:workspaces :transforms-basic}
        (mt/with-temp [:model/Database database {:engine :h2 :details details}]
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
            (f database fields))))
      (finally
        (exec! details "SHUTDOWN")))))

(defn- table-id [database table-name]
  (t2/select-one-pk :model/Table :db_id (:id database) :name table-name))

(defn- own-workspace! [worktree-id database schema]
  (mdb/with-worktree-scope worktree-id
    (ws/set-worktree-workspace! [{:database_id (:id database) :schema schema :details (:details database)}])))

(defn- remap-orders! [worktree-id database schema]
  (mdb/with-worktree-scope worktree-id
    (ws.table-remapping/add-mapping! (:id database)
                                     {:db "" :schema "PUBLIC" :table "ORDERS"}
                                     {:db "" :schema schema :table "PUBLIC__ORDERS"})))

(defn- record-copy!
  "What a run in the worktree with `worktree-id` does after it wrote its copy of ORDERS."
  [worktree-id database]
  (mdb/with-worktree-scope worktree-id
    (sync/record-worktree-copy! (lib.metadata/database (lib-be/application-database-metadata-provider (:id database)))
                                {:schema "PUBLIC" :name "ORDERS"})))

(defn- copy-orders!
  "Give the worktree with `worktree-id` a workspace with the output schema `schema` and its copy of ORDERS."
  [worktree-id database schema]
  (own-workspace! worktree-id database schema)
  (remap-orders! worktree-id database schema)
  (record-copy! worktree-id database))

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
                        #(record-copy! worktree-id database)]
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
             (exec! (:details database) "UPDATE WS_A.PUBLIC__ORDERS SET STATUS = 'copy a, run 2'")
             (record-copy! a-id database)
             (is (= ["copy a, run 2"] (listed-values a-id status)))
             (is (= ["copy b"] (listed-values b-id status))))))))))

(deftest list-values-before-the-copy-is-recorded-test
  (testing "a worktree reads its copy from the moment the remapping is there, so its values are its own before, and
            without, a record of the copy"
    (do-with-orders!
     (fn [database {:keys [status]}]
       (worktree.tu/with-worktree [worktree-id]
         (own-workspace! worktree-id database "WS_A")
         (testing "with no remapping it reads the production table, and shares its values"
           (is (= ["production"] (listed-values worktree-id status)))
           (is (= ["production"] (shared-values status))))
         (remap-orders! worktree-id database "WS_A")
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
