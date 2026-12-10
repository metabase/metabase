(ns metabase-enterprise.sandbox.models.sandbox-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.sandbox.models.sandbox-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.sandbox.models.sandbox :as sandboxes]
   [metabase-enterprise.sandbox.schema :as sandbox.schema]
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

(defn- create-and-delete-sandbox!
  "Create `sandbox` through [[sandboxes/create-sandboxes!]], delete it again, and return `:ok`."
  [sandbox]
  (let [[{sandbox-id :id}] (sandboxes/create-sandboxes! [sandbox])]
    (t2/delete! :model/Sandbox :id sandbox-id)
    :ok))

(deftest disallow-changing-table-id-test
  (testing "You can't change the table_id of a sandbox after it has been created."
    (mt/with-temp [:model/Sandbox gtap {:table_id (mt/id :venues)
                                        :group_id (u/the-id (perms-group/all-users))}]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"You cannot change the table of a sandbox"
           (t2/update! :model/Sandbox :id (:id gtap) {:table_id (mt/id :checkins)}))))))

(deftest group-id-is-frozen-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                 :model/PermissionsGroup {other-group-id :id} {}
                 :model/Sandbox          {sandbox-id :id} {:table_id (mt/id :venues) :group_id group-id}]
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"You cannot change the group of a sandbox"
         (t2/update! :model/Sandbox :id sandbox-id {:group_id other-group-id})))
    (is (= group-id (t2/select-one-fn :group_id :model/Sandbox :id sandbox-id)))
    (testing "writing the same group id is no change"
      (is (= 0 (t2/update! :model/Sandbox :id sandbox-id {:group_id group-id}))))))

(deftest attribute-remappings-shape-test
  (testing "schema"
    (doseq [remappings [{"cat" true} {"" "CATEGORY_ID"}]]
      (is (not (mr/validate ::sandbox.schema/sandbox.update {:id 1 :attribute_remappings remappings}))))
    (is (mr/validate ::sandbox.schema/sandbox.update {:id 1 :attribute_remappings {"cat" "CATEGORY_ID"}})))
  (testing "update normalizes the stored remappings"
    (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                   :model/Sandbox {sandbox-id :id} {:table_id             (mt/id :venues)
                                                    :group_id             group-id
                                                    :attribute_remappings {"cat" "CATEGORY_ID"}}]
      (is (= 1 (t2/update! :model/Sandbox :id sandbox-id {:attribute_remappings {:cat (mt/id :venues :category_id)}})))
      (is (= {"cat" (mt/id :venues :category_id)}
             (t2/select-one-fn :attribute_remappings :model/Sandbox :id sandbox-id))))))

(deftest card-columns-checked-only-when-card-changes-test
  (testing "an update checks the sandbox Card's columns against the Table only when it sets the Card"
    (let [mp    (mt/metadata-provider)
          query (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
      (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                     :model/Card             {card-id :id}  {:dataset_query   query
                                                             :result_metadata (qp.preprocess/query->expected-cols query)}
                     :model/Card             {other-id :id} {:dataset_query   query
                                                             :result_metadata (qp.preprocess/query->expected-cols query)}
                     :model/Sandbox          {sandbox-id :id} {:table_id (mt/id :venues) :group_id group-id :card_id card-id}]
        (let [checks (atom 0)]
          (mt/with-dynamic-fn-redefs [sandboxes/table-field-names->cols (let [f (mt/original-fn #'sandboxes/table-field-names->cols)]
                                                                          (fn [database-id table-id] (swap! checks inc) (f database-id table-id)))]
            (sandboxes/update-sandboxes! [{:id sandbox-id :attribute_remappings {"cat" "CATEGORY_ID"}}])
            (is (= 0 @checks))
            (sandboxes/update-sandboxes! [{:id sandbox-id :card_id card-id}])
            (is (= 0 @checks))
            (sandboxes/update-sandboxes! [{:id sandbox-id :card_id other-id}])
            (is (= 1 @checks))))))))

(deftest insert-removes-native-access-of-each-group-test
  (mt/with-temp [:model/PermissionsGroup {group-1 :id} {}
                 :model/PermissionsGroup {group-2 :id} {}
                 :model/PermissionsGroup {group-3 :id} {}]
    (perms/set-database-permission! group-1 (mt/id) :perms/create-queries :query-builder-and-native)
    (perms/set-database-permission! group-2 (mt/id) :perms/create-queries :query-builder-and-native)
    (perms/set-database-permission! group-3 (mt/id) :perms/create-queries :no)
    (try
      (doseq [sandbox [{:table_id (mt/id :venues) :group_id group-1}
                       {:table_id (mt/id :checkins) :group_id group-2}
                       {:table_id (mt/id :venues) :group_id group-3}]]
        (sandboxes/create-sandboxes! [sandbox]))
      (is (= {(mt/id :venues) :query-builder}
             (perms/table-permissions-for-groups #{group-1} :perms/create-queries {(mt/id :venues) (mt/id)})))
      (is (= {(mt/id :checkins) :query-builder}
             (perms/table-permissions-for-groups #{group-2} :perms/create-queries {(mt/id :checkins) (mt/id)})))
      (testing "a group without native access keeps its access"
        (is (= {(mt/id :venues) :no}
               (perms/table-permissions-for-groups #{group-3} :perms/create-queries {(mt/id :venues) (mt/id)}))))
      (finally
        (t2/delete! :model/Sandbox :group_id [:in #{group-1 group-2 group-3}])))))

(deftest disallow-queries-that-add-columns-test
  (testing "Don't allow saving a Sandboxing query that contains columns not in the Table it replaces (#13715)"
    (doseq [[msg f] {"Create a new GTAP"
                     (fn [query]
                       (mt/with-temp [:model/Card card {:dataset_query   query
                                                        :result_metadata (qp.preprocess/query->expected-cols query)}]
                         (create-and-delete-sandbox! {:table_id (mt/id :venues)
                                                      :group_id (u/the-id (perms-group/all-users))
                                                      :card_id  (:id card)})))

                     "Update an existing GTAP"
                     (fn [query]
                       (mt/with-temp [:model/Card                   card {:dataset_query   query
                                                                          :result_metadata (qp.preprocess/query->expected-cols query)}
                                      :model/Sandbox gtap {:table_id (mt/id :venues)
                                                           :group_id (u/the-id (perms-group/all-users))}]
                         (sandboxes/update-sandboxes! [{:id (:id gtap) :card_id (:id card)}])
                         :ok))

                     "Update query for Card associated with an existing GTAP"
                     (fn [query]
                       (mt/with-temp [:model/Card                   card {:dataset_query   (mt/mbql-query venues)
                                                                          :result_metadata (qp.preprocess/query->expected-cols (mt/mbql-query venues))}
                                      :model/Sandbox _    {:table_id (mt/id :venues)
                                                           :group_id (u/the-id (perms-group/all-users))
                                                           :card_id  (:id card)}]
                         (t2/update! :model/Card :id (:id card) {:dataset_query query})
                         :ok))}]
      (testing (str "\n" msg "\n")
        (testing "sanity check"
          (is (= :ok
                 (f (mt/mbql-query venues)))))
        (testing "removing columns = ok"
          (is (= :ok
                 (f (mt/mbql-query venues {:fields [$id $name]})))))
        (testing "changing order of columns = ok"
          (is (= :ok
                 (f (mt/mbql-query venues
                      {:fields (for [id (shuffle (map :id (qp.preprocess/query->expected-cols (mt/mbql-query venues))))]
                                 [:field id nil])})))))))))

(deftest disallow-queries-that-change-types-test
  (testing "Don't allow saving a Sandboxing query that changes the type of a column vs. the type in the Table it replaces (#13715)"
    (mt/with-premium-features #{:sandboxes}
      (doseq [[msg f] {"Create a new GTAP"
                       (fn [metadata]
                         (mt/with-temp [:model/Card card {:dataset_query   (mt/mbql-query venues)
                                                          :result_metadata metadata}]
                           (create-and-delete-sandbox! {:table_id (mt/id :venues)
                                                        :group_id (u/the-id (perms-group/all-users))
                                                        :card_id  (:id card)})))

                       "Update an existing GTAP"
                       (fn [metadata]
                         (mt/with-temp [:model/Card                   card {:dataset_query   (mt/mbql-query venues)
                                                                            :result_metadata metadata}
                                        :model/Sandbox gtap {:table_id (mt/id :venues)
                                                             :group_id (u/the-id (perms-group/all-users))}]
                           (sandboxes/update-sandboxes! [{:id (:id gtap) :card_id (:id card)}])
                           :ok))}]
        (testing (str "\n" msg "\n")
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Sandbox Questions can't return columns that have different types than the Table they are sandboxing"
               (f (-> (vec (qp.preprocess/query->expected-cols (mt/mbql-query venues)))
                      (assoc-in [0 :base_type] :type/Text)))))
          (testing "type changes to a descendant type = ok"
            (is (= :ok
                   (f
                    (-> (vec (qp.preprocess/query->expected-cols (mt/mbql-query venues)))
                        (assoc-in [0 :base_type] :type/BigInteger)))))))))))

(deftest add-sandboxes-to-permissions-graph-test
  (mt/with-premium-features #{:sandboxes}
    (mt/with-full-data-perms-for-all-users!
      (testing "Sandbox definitions in the DB are automatically added to the permissions graph"
        (mt/with-temp [:model/Sandbox _gtap {:table_id (mt/id :venues)
                                             :group_id (u/the-id (perms-group/all-users))}]
          (is (partial=
               {(u/the-id (perms-group/all-users))
                {(mt/id)
                 {:view-data
                  {"PUBLIC"
                   {(mt/id :venues) :sandboxed}}}}}
               (sandboxes/add-sandboxes-to-permissions-graph {})))))
      (testing "When perms are set at the DB level, incorporating a sandbox breaks them out to table-level"
        (mt/with-temp [:model/Sandbox _gtap {:table_id (mt/id :venues)
                                             :group_id (u/the-id (perms-group/all-users))}]
          (is (partial=
               {(u/the-id (perms-group/all-users))
                {(mt/id)
                 {:view-data {"PUBLIC"
                              {(mt/id :venues) :sandboxed}}}}}
               (sandboxes/add-sandboxes-to-permissions-graph
                {(u/the-id (perms-group/all-users))
                 {(mt/id)
                  {:view-data :unrestricted}}})))))
      (testing "When perms are set at the schema level, incorporating a sandbox breaks them out to table-level"
        (mt/with-temp [:model/Sandbox _gtap {:table_id (mt/id :venues)
                                             :group_id (u/the-id (perms-group/all-users))}]
          (is (partial=
               {(u/the-id (perms-group/all-users))
                {(mt/id)
                 {:view-data
                  {"PUBLIC"
                   {(mt/id :venues) :sandboxed}}}}}
               (sandboxes/add-sandboxes-to-permissions-graph
                {(u/the-id (perms-group/all-users))
                 {(mt/id)
                  {:view-data :unrestricted}}}))))))))

(defn- delete-sandboxes-count!
  "The number of statements that deleting `n` Sandboxes, each of a new group, runs."
  [n]
  (mt/with-model-cleanup [:model/Sandbox :model/PermissionsGroup]
    (let [group-ids   (t2/insert-returning-pks! :model/PermissionsGroup
                                                (for [_ (range n)] {:name (mt/random-name)}))
          sandbox-ids (t2/insert-returning-pks! :model/Sandbox
                                                (for [group-id group-ids]
                                                  {:group_id group-id :table_id (mt/id :venues)}))]
      (t2/with-call-count [call-count]
        (sandboxes/delete-sandboxes! sandbox-ids)
        (is (not (t2/exists? :model/Sandbox :id [:in sandbox-ids])))
        (call-count)))))

(deftest delete-sandboxes-runs-fixed-statement-count-test
  (delete-sandboxes-count! 1)
  (is (= (delete-sandboxes-count! 2) (delete-sandboxes-count! 6))))

(deftest delete-sandboxes-statement-count-does-not-grow-with-rows-test
  (mt/with-temp [:model/PermissionsGroup {group-1 :id} {}
                 :model/PermissionsGroup {group-2 :id} {}
                 :model/PermissionsGroup {group-3 :id} {}]
    (mt/with-model-cleanup [:model/Sandbox]
      (let [table-ids (mapv mt/id [:venues :checkins :users :categories :orders :people])
            counted   (fn [group-id n]
                        (let [ids (t2/insert-returning-pks! :model/Sandbox
                                                            (mapv #(hash-map :group_id group-id :table_id %)
                                                                  (take n table-ids)))]
                          (events.tu/statement-count! #(sandboxes/delete-sandboxes! ids))))]
        (counted group-1 1)
        (is (= (counted group-2 2) (counted group-3 6)))))))

(deftest update-sandboxes-statement-count-does-not-grow-with-rows-test
  (mt/with-temp [:model/PermissionsGroup {group-1 :id} {}
                 :model/PermissionsGroup {group-2 :id} {}
                 :model/PermissionsGroup {group-3 :id} {}]
    (mt/with-model-cleanup [:model/Sandbox]
      (let [table-ids (mapv mt/id [:venues :checkins :users :categories :orders :people])
            changes   {:card_id nil :attribute_remappings {"cat" "CATEGORY_ID"}}
            counted   (fn [group-id n]
                        (let [ids (t2/insert-returning-pks! :model/Sandbox
                                                            (mapv #(hash-map :group_id group-id :table_id %)
                                                                  (take n table-ids)))]
                          (sandboxes/update-sandboxes! (mapv (fn [row-id] (assoc (select-keys changes [:attribute_remappings]) :id row-id)) (take-nth 2 ids)))
                          (events.tu/statement-count! #(sandboxes/update-sandboxes! (mapv (fn [id] (assoc changes :id id)) ids)))))]
        (counted group-1 1)
        (is (= (counted group-2 2) (counted group-3 6)))))))

(deftest update-sandboxes-refuses-in-input-order-test
  (mt/with-temp [:model/PermissionsGroup {group-1 :id} {}
                 :model/PermissionsGroup {group-2 :id} {}
                 :model/Sandbox          {venues :id} {:group_id group-1 :table_id (mt/id :venues)}
                 :model/Sandbox          {users :id}  {:group_id group-2 :table_id (mt/id :users)}]
    (testing "a change of the group of a Sandbox is refused and writes nothing"
      (let [before (t2/select-one-fn :attribute_remappings :model/Sandbox :id venues)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You cannot change the group of a sandbox"
                              (sandboxes/update-sandboxes! (mapv #(hash-map :id %
                                                                            :group_id group-1
                                                                            :attribute_remappings {"cat" "CATEGORY_ID"})
                                                                 [venues users]))))
        (is (= before (t2/select-one-fn :attribute_remappings :model/Sandbox :id venues)))))
    (testing "a row whose Sandbox does not exist is skipped and the others are written"
      (is (nil? (sandboxes/update-sandboxes! (mapv #(hash-map :id % :attribute_remappings {"cat" "CATEGORY_ID"})
                                                   [users venues Integer/MAX_VALUE]))))
      (is (= {"cat" "CATEGORY_ID"} (t2/select-one-fn :attribute_remappings :model/Sandbox :id users))))))

(deftest update-and-delete-sandboxes-publish-one-event-test
  (mt/with-temp [:model/PermissionsGroup {group-1 :id} {}
                 :model/PermissionsGroup {group-2 :id} {}]
    (mt/with-model-cleanup [:model/Sandbox]
      (let [table-ids (mapv mt/id [:venues :checkins :users :categories :orders :people])]
        (doseq [[group-id n] [[group-1 2] [group-2 6]]]
          (let [ids (t2/insert-returning-pks! :model/Sandbox (mapv #(hash-map :group_id group-id :table_id %) (take n table-ids)))]
            (testing (str "update of " n " sandboxes publishes one update event")
              (is (= [:event/sandbox-update]
                     (events.tu/published-topics!
                      #(sandboxes/update-sandboxes! (mapv (fn [id] {:id id :attribute_remappings {"cat" "CATEGORY_ID"}}) ids))))))
            (testing (str "delete of " n " sandboxes publishes one delete event")
              (is (= [:event/sandbox-delete]
                     (events.tu/published-topics! #(sandboxes/delete-sandboxes! ids)))))))))))

(defn- create-sandboxes-row-by-row!
  "Insert each of `rows` after taking native query access away from its group on the Database of its Table where the
  group has it on that Table, one row after another."
  [rows]
  (doseq [{:keys [group_id table_id] :as row} rows]
    (let [db-id (t2/select-one-fn :db_id :model/Table :id table_id)]
      (when (= :query-builder-and-native
               (get (perms/table-permissions-for-groups #{group_id} :perms/create-queries {table_id db-id}) table_id))
        (perms/set-database-permission! group_id db-id :perms/create-queries :query-builder)))
    (t2/insert! :model/Sandbox row)))

(defn- stored-permissions-by-role
  "The DataPermissions rows on the Databases with `db-ids` of each group of `role->group-id`, without ids, by role."
  [role->group-id db-ids]
  (let [group-id->role (zipmap (vals role->group-id) (keys role->group-id))]
    (update-vals (group-by (comp group-id->role :group_id)
                           (t2/select :model/DataPermissions
                                      :group_id [:in (vals role->group-id)]
                                      :db_id    [:in db-ids]))
                 (fn [rows]
                   (frequencies (map (juxt :perm_type :perm_value :db_id :table_id :schema_name) rows))))))

(deftest create-sandboxes-matches-row-by-row-on-mixed-batch-test
  (mt/with-temp [:model/Database {db-1 :id} {}
                 :model/Database {db-2 :id} {}
                 :model/Table    {a-1 :id}  {:db_id db-1 :schema "PUBLIC" :name "A1"}
                 :model/Table    {a-2 :id}  {:db_id db-1 :schema "PUBLIC" :name "A2"}
                 :model/Table    {b-1 :id}  {:db_id db-2 :schema "PUBLIC" :name "B1"}
                 :model/Table    {b-2 :id}  {:db_id db-2 :schema "PUBLIC" :name "B2"}]
    (mt/with-model-cleanup [:model/Sandbox :model/PermissionsGroup]
      (let [roles        [:native-on-one-db :no-native :native-on-two-dbs :granular :native-sandboxed-on-two-dbs]
            groups!      (fn [tag]
                           (zipmap roles (t2/insert-returning-pks! :model/PermissionsGroup
                                                                   (for [role roles] {:name (str "mixed " tag " " (name role))}))))
            set-up!      (fn [{:keys [native-on-one-db no-native native-on-two-dbs granular native-sandboxed-on-two-dbs]}]
                           (perms/set-database-permission! native-on-one-db db-1 :perms/create-queries :query-builder-and-native)
                           (perms/set-database-permission! no-native db-1 :perms/create-queries :query-builder)
                           (doseq [group-id [native-on-two-dbs native-sandboxed-on-two-dbs granular]]
                             (perms/set-database-permission! group-id db-1 :perms/create-queries :query-builder-and-native))
                           (doseq [group-id [native-on-two-dbs native-sandboxed-on-two-dbs]]
                             (perms/set-database-permission! group-id db-2 :perms/create-queries :query-builder-and-native))
                           (perms/set-table-permissions! granular :perms/create-queries {b-1 :query-builder b-2 :no}))
            rows         (fn [{:keys [native-on-one-db no-native native-on-two-dbs granular native-sandboxed-on-two-dbs]}]
                           [{:group_id native-on-one-db :table_id a-1}
                            {:group_id no-native :table_id a-1}
                            {:group_id native-sandboxed-on-two-dbs :table_id a-2}
                            {:group_id native-on-one-db :table_id a-2}
                            {:group_id granular :table_id b-2}
                            {:group_id native-on-two-dbs :table_id b-1}
                            {:group_id granular :table_id a-1}
                            {:group_id native-sandboxed-on-two-dbs :table_id b-2}])
            batch        (groups! "batch")
            row-by-row (groups! "one at a time")]
        (set-up! batch)
        (set-up! row-by-row)
        (sandboxes/create-sandboxes! (rows batch))
        (create-sandboxes-row-by-row! (rows row-by-row))
        (testing "every group holds the same permission rows as when its sandboxes are created one at a time"
          (is (= (stored-permissions-by-role row-by-row [db-1 db-2])
                 (stored-permissions-by-role batch [db-1 db-2]))))
        (testing "native access is taken away only on the Databases of the new sandboxes where the group had it"
          (let [value (fn [role table-id db-id]
                        (get (perms/table-permissions-for-groups #{(batch role)} :perms/create-queries {table-id db-id})
                             table-id))]
            (is (= {:native-on-one-db            [:query-builder :query-builder]
                    :no-native                   [:query-builder]
                    :native-on-two-dbs           [:query-builder-and-native :query-builder]
                    :granular                    [:query-builder :query-builder :no]
                    :native-sandboxed-on-two-dbs [:query-builder :query-builder]}
                   {:native-on-one-db            [(value :native-on-one-db a-1 db-1) (value :native-on-one-db a-2 db-1)]
                    :no-native                   [(value :no-native a-1 db-1)]
                    :native-on-two-dbs           [(value :native-on-two-dbs a-1 db-1) (value :native-on-two-dbs b-1 db-2)]
                    :granular                    [(value :granular a-1 db-1) (value :granular b-1 db-2) (value :granular b-2 db-2)]
                    :native-sandboxed-on-two-dbs [(value :native-sandboxed-on-two-dbs a-1 db-1)
                                                  (value :native-sandboxed-on-two-dbs b-1 db-2)]}))))))))

(deftest create-sandboxes-statement-count-does-not-grow-with-rows-test
  (mt/with-premium-features #{:sandboxes}
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mt/with-model-cleanup [:model/Sandbox :model/PermissionsGroup]
        (let [table-ids (vec (t2/insert-returning-pks! :model/Table (for [i (range 16)]
                                                                      (merge (mt/with-temp-defaults :model/Table)
                                                                             {:db_id db-id :schema "PUBLIC" :name (str "T" i)}))))
              groups!   (fn [tag n]
                          (vec (t2/insert-returning-pks! :model/PermissionsGroup
                                                         (for [i (range n)] {:name (format "sandbox count %s %d %d" tag n i)}))))
              native!   (fn [group-ids]
                          (doseq [group-id group-ids]
                            (perms/set-database-permission! group-id db-id :perms/create-queries :query-builder-and-native)))
              counted   (fn [thunk] (t2/with-call-count [call-count] (thunk) (call-count)))]
          (testing "one group with native access, n Tables"
            (let [run (fn [n]
                        (let [[group-id] (groups! "one group" n)]
                          (native! [group-id])
                          (counted #(sandboxes/create-sandboxes! (mapv (fn [table-id] {:group_id group-id :table_id table-id})
                                                                       (take n table-ids))))))]
              (run 2)
              (is (= (run 4) (run 16)))))
          (testing "n groups with native access, one Table each"
            (let [run (fn [n]
                        (let [group-ids (groups! "distinct groups" n)]
                          (native! group-ids)
                          (counted #(sandboxes/create-sandboxes! (mapv (fn [group-id table-id] {:group_id group-id :table_id table-id})
                                                                       group-ids table-ids)))))]
              (run 2)
              (is (= (run 4) (run 16)))))
          (testing "n new sandboxes of a permissions graph, one group"
            (let [run (fn [n]
                        (let [[group-id] (groups! "graph" n)]
                          (native! [group-id])
                          (counted #(sandboxes/upsert-sandboxes-for-graph! (mapv (fn [table-id] {:group_id group-id :table_id table-id})
                                                                                 (take n table-ids))
                                                                           nil))))]
              (run 2)
              (is (= (run 4) (run 16))))))))))

(deftest create-sandboxes-with-cards-statement-count-test
  (testing "sandboxes with Cards on fresh Tables are checked against the Database of each Table in as many statements for 2 rows as for 6"
    (mt/with-premium-features #{:sandboxes}
      (let [mp    (mt/metadata-provider)
            query (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
        (mt/with-temp [:model/Database {db-id :id}   {}
                       :model/Card     {card-id :id} {:dataset_query   query
                                                      :result_metadata (qp.preprocess/query->expected-cols query)}]
          ;; the Tables are on `db-id`, and a Sandbox's Card must be on the Database of its Table
          (t2/update! (t2/table-name :model/Card) :id card-id {:database_id db-id})
          (mt/with-model-cleanup [:model/Sandbox :model/PermissionsGroup :model/Table]
            (let [checked (atom #{})
                  run     (fn [n]
                            (let [table-ids (vec (t2/insert-returning-pks! :model/Table
                                                                           (for [i (range n)]
                                                                             (merge (mt/with-temp-defaults :model/Table)
                                                                                    {:db_id db-id :schema "PUBLIC" :name (format "S%d_%d" n i)}))))
                                  group-ids (vec (t2/insert-returning-pks! :model/PermissionsGroup
                                                                           (for [i (range n)] {:name (format "sandbox card count %d %d" n i)})))]
                              (mt/with-dynamic-fn-redefs [sandboxes/table-field-names->cols (fn [database-id _table-id]
                                                                                              (swap! checked conj database-id)
                                                                                              {})]
                                (t2/with-call-count [call-count]
                                  (sandboxes/create-sandboxes! (mapv (fn [group-id table-id]
                                                                       {:group_id group-id :table_id table-id :card_id card-id})
                                                                     group-ids table-ids))
                                  (call-count)))))]
              (run 1)
              (is (= (run 2) (run 6)))
              (is (= #{db-id} @checked)))))))))

(deftest create-sandboxes!-refuses-worktree-card-test
  (mt/with-premium-features #{:sandboxes}
    (mt/with-temp [:model/PermissionsGroup   {group-id :id}    {}
                   :model/RemoteSyncWorktree {worktree-id :id} {:branch "test-branch"}]
      (mdb/with-worktree-scope worktree-id
        (mt/with-temp [:model/Card {card-id :id} {}]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A sandbox can only use a Card of the default worktree"
                                (sandboxes/create-sandboxes! [{:group_id group-id
                                                               :table_id (mt/id :venues)
                                                               :card_id  card-id}]))))))))

(deftest sandbox-card-goes-only-with-its-sandbox-test
  (testing "not even an admin may delete the card of a Sandbox, here an ordinary question as before the upgrade
           converts the Sandbox: it goes only with the Sandbox"
    (mt/with-premium-features #{:sandboxes}
      (let [mp (mt/metadata-provider)]
        (mt/with-temp [:model/PermissionsGroup group {}
                       :model/Collection       coll  {}
                       :model/Card             card  {:collection_id (:id coll)
                                                      :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                       :model/Card             other {:collection_id (:id coll)}
                       :model/Sandbox          _     {:table_id (mt/id :venues), :group_id (:id group), :card_id (:id card)}]
          (testing "through DELETE /api/card/:id"
            (mt/user-http-request :crowberto :delete 400 (str "card/" (:id card)))
            (is (t2/exists? :model/Card :id (:id card))))
          (testing "through the delete of its Collection"
            (mt/with-test-user :crowberto
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"delete the sandbox instead"
                                    (collection/delete-collections! [(:id coll)]))))
            (is (t2/exists? :model/Collection :id (:id coll)))
            (is (t2/exists? :model/Card :id (:id card)))
            (is (t2/exists? :model/Card :id (:id other))))
          (is (t2/exists? :model/Sandbox :card_id (:id card)))
          (testing "control: an admin deletes a card no Sandbox uses"
            (mt/user-http-request :crowberto :delete 204 (str "card/" (:id other)))
            (is (not (t2/exists? :model/Card :id (:id other))))))))))

(deftest sandbox-card-on-another-database-is-refused-test
  (testing "a Sandbox's Card must be on the Database of its Table"
    (mt/with-premium-features #{:sandboxes}
      (let [mp      (mt/metadata-provider)
            query   (lib/query mp (lib.metadata/table mp (mt/id :venues)))
            refusal (fn [thunk]
                      (try (thunk) nil
                           (catch clojure.lang.ExceptionInfo e
                             (select-keys (ex-data e) [:status-code :reason]))))]
        (mt/with-temp [:model/Database         {other-db :id}   {}
                       :model/PermissionsGroup {group-id :id}   {}
                       :model/PermissionsGroup {group-2 :id}    {}
                       :model/Card             {card-id :id}    {:dataset_query   query
                                                                 :result_metadata (qp.preprocess/query->expected-cols query)}
                       :model/Card             {other-id :id}   {}
                       :model/Sandbox          {sandbox-id :id} {:group_id group-id :table_id (mt/id :venues) :card_id card-id}]
          (t2/update! (t2/table-name :model/Card) :id other-id {:database_id other-db})
          (testing "on create"
            (is (= {:status-code 400 :reason :other-database}
                   (refusal #(sandboxes/create-sandboxes! [{:group_id group-2 :table_id (mt/id :venues) :card_id other-id}]))))
            (is (not (t2/exists? :model/Sandbox :group_id group-2))))
          (testing "on update"
            (is (= {:status-code 400 :reason :other-database}
                   (refusal #(sandboxes/update-sandboxes! [{:id sandbox-id :card_id other-id}]))))
            (is (= card-id (t2/select-one-fn :card_id :model/Sandbox :id sandbox-id))))
          (testing "control: a Card on the Database of the Table is accepted"
            (is (= :ok (create-and-delete-sandbox! {:group_id group-2 :table_id (mt/id :venues) :card_id card-id})))))))))
