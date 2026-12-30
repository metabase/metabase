(ns metabase-enterprise.permission-debug.reasons-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.permission-debug.impl :as permission-debug.impl]
   [metabase-enterprise.permission-debug.reasons :as reasons]
   [metabase-enterprise.sandbox.test-util :as met]
   [metabase.audit-app.core :as audit]
   [metabase.collections.models.collection :as collection]
   [metabase.collections.models.collection.root :as collection.root]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.query-permissions.core :as query-perms]
   [metabase.query-processor :as qp]
   [metabase.request.core :as request]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(use-fixtures :each (fn [thunk]
                      (mt/with-premium-features #{:advanced-permissions :sandboxes :database-routing}
                        (thunk))))

(defn- debug
  "The answer for `user-id`, asked as the admin who asks the endpoint."
  [action-type user-id model-id]
  (request/with-current-user (mt/user->id :crowberto)
    (permission-debug.impl/debug-permissions {:user-id user-id :model-id model-id :action-type action-type})))

(defn- group-values
  "The `{group-name value}` of a reason's `:groups`."
  [reason]
  (into {} (map (juxt :group-name :value)) (:groups reason)))

(defn- table-entry
  [result table-name]
  (some #(when (= table-name (:name %)) %) (-> result :reasons :tables)))

(defn- run-error
  "Nil when the User with `user-id` can run the question with `card-id`, else what the run says."
  [user-id card-id]
  (let [response (mt/user-http-request user-id :post (format "card/%d/query" card-id))]
    (when-not (= "completed" (:status response))
      (str (or (:error response) response)))))

(defn- run-failure
  "The messages of what the server throws when the User with `user-id` runs the question with `card-id`. The response
  to a person with row and column security leaves them out."
  [user-id card-id]
  (try
    (request/with-current-user user-id
      (qp/process-query (t2/select-one-fn :dataset_query :model/Card :id card-id)))
    nil
    (catch Throwable e
      (str/join "\n" (keep ex-message (u/full-exception-chain e))))))

(defn- table-query
  "A query of the test data Table `table-name`."
  [table-name]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id table-name)))))

(defn- joined-query
  "A query of the test data Table `table-name` joined to `other-table` on `field-name` = the other Table's id."
  [table-name field-name other-table]
  (let [mp (mt/metadata-provider)]
    (lib/join (table-query table-name)
              (lib/join-clause (lib.metadata/table mp (mt/id other-table))
                               [(lib/= (lib.metadata/field mp (mt/id table-name field-name))
                                       (lib.metadata/field mp (mt/id other-table :id)))]))))

(defn- card-query
  "A query of the Card with `card-id`."
  [card-id]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/card mp card-id))))

(defn- category-sandbox []
  {:attribute_remappings {"category" [:dimension [:field (mt/id :venues :category_id) nil]]}})

(defn- grant-venues! [group]
  (perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
  (perms/set-table-permission! group (mt/id :venues) :perms/create-queries :query-builder))

(deftest collection-read-reasons-test
  (mt/with-temp [:model/PermissionsGroup {sales-id :id :as sales} {:name "Sales"}
                 :model/PermissionsGroup {support-id :id :as support} {:name "Support"}
                 :model/User {user-id :id} {}
                 :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                 :model/PermissionsGroupMembership _ {:user_id user-id :group_id sales-id}
                 :model/PermissionsGroupMembership _ {:user_id user-id :group_id support-id}
                 :model/Collection {collection-id :id :as collection} {}
                 :model/Card {card-id :id} {:collection_id collection-id}]
    (perms/revoke-collection-permissions! (perms/all-users-group) collection)
    (perms/grant-collection-readwrite-permissions! sales collection)
    (perms/grant-collection-read-permissions! support collection)
    (let [result (debug :card/read user-id card-id)]
      (testing "the verdict is master's read check as the person"
        (is (= "allow" (:decision result)))
        (is (= card-id (:id (mt/user-http-request user-id :get 200 (str "card/" card-id))))))
      (testing "each group the person is in gives its own value, and the most permissive decides"
        (is (= {"All Users" "none" "Sales" "curate" "Support" "view"}
               (group-values (-> result :reasons :collection))))
        (is (= "curate" (-> result :reasons :collection :value)))
        (is (= ["Sales"] (->> (-> result :reasons :collection :groups) (filter :applies?) (map :group-name)))))
      (testing "a person in no group that grants it can't read it"
        (mt/with-temp [:model/User {other-id :id} {}]
          (let [denied (debug :card/read other-id card-id)]
            (is (= "denied" (:decision denied)))
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request other-id :get 403 (str "card/" card-id))))
            (is (= "none" (-> denied :reasons :collection :value)))
            (is (empty? (filter :applies? (-> denied :reasons :collection :groups))))))))))

(deftest personal-collection-reasons-test
  (mt/with-temp [:model/User {owner-id :id} {}
                 :model/User {other-id :id} {}]
    (let [personal-id (:id (collection/user->personal-collection owner-id))]
      (mt/with-temp [:model/Card {card-id :id} {:collection_id personal-id}]
        (testing "the owner has their personal collection by rule"
          (is (=? {:personal? true, :by-rule true}
                  (-> (debug :card/read owner-id card-id) :reasons :collection))))
        (testing "anyone else is told it is a personal collection, and has nothing by rule"
          (is (=? {:personal? true, :by-rule false, :value "none"}
                  (-> (debug :card/read other-id card-id) :reasons :collection))))))))

(deftest row-and-column-security-reasons-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Sales"}
                   :model/User {user-id :id} {:login_attributes {"category" "2"}}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/Sandbox _ (merge {:group_id group-id :table_id (mt/id :venues) :card_id nil}
                                           (category-sandbox))
                   :model/Card {card-id :id} {:dataset_query (table-query :venues)}]
      (grant-venues! group)
      (is (nil? (run-error user-id card-id)))
      (let [result  (debug :card/query user-id card-id)
            venues  (table-entry result "Venues")
            sandbox (first (:sandboxes venues))]
        (testing "the segment says the rows are filtered"
          (is (= #{"sandboxed"} (:segment result))))
        (testing "the filter reads as attribute, the person's value and the column's display names"
          (is (= "Sales" (:group-name sandbox)))
          (is (true? (:enforced? sandbox)))
          (is (= [{:attribute "category" :value "2" :column "Venues.Category ID" :missing? false}]
                 (:filters sandbox))))
        (testing "each group's View data value is listed, the group with the rule applying"
          (is (= {"All Users" "blocked" "Sales" "unrestricted"} (group-values (:view-data venues))))
          (is (= ["Sales"] (->> (:view-data venues) :groups (filter :applies?) (map :group-name)))))
        (testing "the other permissions of the table are per group as well"
          (is (= "query-builder" (-> venues :create-queries :value)))
          (is (= "no" (-> venues :download-results :value))))))))

(deftest missing-attribute-still-lists-the-rule-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                   :model/User {user-id :id} {}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/Sandbox _ (merge {:group_id group-id :table_id (mt/id :venues) :card_id nil}
                                           (category-sandbox))
                   :model/Card {card-id :id} {:dataset_query (table-query :venues)}]
      (grant-venues! group)
      (perms/set-database-permission! group (mt/id) :perms/download-results :one-million-rows)
      (testing "a download that depends on the run is as open as the run"
        (is (= "undecided" (:decision (debug :card/download-data user-id card-id)))))
      (testing "preparing the query as the person throws"
        (is (re-find #"requires user attribute" (str (run-error user-id card-id)))))
      (let [result (debug :card/query user-id card-id)]
        (testing "and the answer still has the table and its rule, in force, with the attribute not set"
          (is (=? [{:enforced? true
                    :filters   [{:attribute "category" :value nil :column "Venues.Category ID" :missing? true}]}]
                  (:sandboxes (table-entry result "Venues")))))
        (testing "with no word on whether the query works"
          (is (= "undecided" (:decision result)))
          (is (not (contains? result :outcome)))
          (is (not (contains? (:reasons result) :problems))))))))

(deftest sandbox-card-joins-in-tables-the-person-is-blocked-on-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-model-cleanup [:model/Card]
      (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                     :model/User {user-id :id} {:login_attributes {"category" "2"}}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                     :model/Card {sandbox-card-id :id} {:dataset_query (joined-query :venues :category_id :categories)}
                     :model/Sandbox sandbox (merge {:group_id group-id :table_id (mt/id :venues) :card_id sandbox-card-id}
                                                   (category-sandbox))
                     :model/Card {card-id :id} {:dataset_query (table-query :venues)}]
        (met/convert-sandbox! sandbox)
        (grant-venues! group)
        (perms/set-table-permission! group (mt/id :categories) :perms/view-data :blocked)
        (is (some? (run-error user-id card-id)))
        (let [result (debug :card/query user-id card-id)]
          (testing "the query is expanded as the person, so the table their policy joins in is checked"
            (is (= "denied" (:decision result)))
            (is (= {"test-data (h2).PUBLIC.CATEGORIES" #{"All Users"
                                                         (:name (t2/select-one :model/PermissionsGroup :id group-id))}}
                   (-> result :data :blocked-tables)))
            (is (some? (table-entry result "Categories")))))))))

(defn- sql-query []
  (lib/native-query (mt/metadata-provider) "SELECT * FROM VENUES"))

(defn- active-test-data-table-ids []
  (t2/select-pks-set :model/Table :db_id (mt/id) :active true))

(defn- reason-table-ids
  [result]
  (into #{} (map :table-id) (-> result :reasons :tables)))

(deftest sql-question-lists-every-table-of-its-database-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/User {user-id :id} {}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/Card {card-id :id} {:name "Venues in SQL" :dataset_query (sql-query)}]
      (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
      (let [result (debug :card/query user-id card-id)]
        (testing "every active table of the database is listed, though the SQL reads one"
          (is (= (active-test-data-table-ids) (reason-table-ids result))))
        (testing "the card is named as SQL, with its database"
          (is (= [{:card-id card-id :name "Venues in SQL" :db-id (mt/id)}]
                 (-> result :reasons :sql-cards))))))))

(deftest runs-that-table-permissions-cannot-answer-are-undecided-test
  (mt/with-temp [:model/Card {card-id :id} {:dataset_query (table-query :venues)}]
    (testing "a query-builder question on an inactive table, whose run is refused"
      (mt/with-temp-vals-in-db :model/Table (mt/id :venues) {:active false}
        (is (= "undecided" (:decision (debug :card/query (mt/user->id :rasta) card-id))))))
    (testing "a SQL question's download isn't refused over an inactive table, which only the permission checks count"
      (mt/with-temp [:model/Card {sql-card-id :id} {:dataset_query (sql-query)}]
        (let [categories-id (mt/id :categories)]
          (mt/with-temp-vals-in-db :model/Table categories-id {:active false}
            (mt/with-no-data-perms-for-all-users!
              (doseq [[permission value] {:perms/view-data        :unrestricted
                                          :perms/create-queries   :query-builder-and-native
                                          :perms/download-results :one-million-rows}]
                (perms/set-database-permission! (perms/all-users-group) (mt/id) permission value))
              (perms/set-table-permission! (perms/all-users-group) categories-id :perms/download-results :no)
              (let [result (debug :card/download-data (mt/user->id :rasta) sql-card-id)]
                (is (= "undecided" (:decision result)))
                (is (=? {:value "one-million-rows" :groups [{:value "one-million-rows" :limiting-table nil}]}
                        (-> result :reasons :download)))))))))
    (testing "a question on a saved question in a collection they can't read, whose run is refused"
      (mt/with-temp [:model/Collection {collection-id :id :as collection} {}
                     :model/Card {source-id :id} {:collection_id collection-id :dataset_query (table-query :venues)}
                     :model/Card {outer-id :id} {:dataset_query (card-query source-id)}]
        (perms/revoke-collection-permissions! (perms/all-users-group) collection)
        (is (some? (run-error (mt/user->id :rasta) outer-id)))
        (is (= "undecided" (:decision (debug :card/query (mt/user->id :rasta) outer-id))))))
    (testing "a question on the audit database, which takes access to the analytics collection too"
      (with-redefs [audit/audit-db-id (mt/id)]
        (is (= "undecided" (:decision (debug :card/query (mt/user->id :rasta) card-id))))))
    (testing "a SQL question that can't be prepared without a parameter value still lists its tables"
      (mt/with-temp [:model/Card {sql-card-id :id}
                     {:dataset_query (mt/native-query
                                      {:query         "SELECT * FROM VENUES WHERE NAME = {{name}}"
                                       :template-tags {"name" {:id "name" :name "name" :display-name "Name"
                                                               :type :text :required true}}})}]
        (let [result (debug :card/query (mt/user->id :rasta) sql-card-id)]
          (is (= "undecided" (:decision result)))
          (is (= [sql-card-id] (map :card-id (-> result :reasons :sql-cards))))
          (is (some? (table-entry result "Venues"))))))))

(deftest query-builder-question-with-a-sql-security-rule-is-not-a-sql-question-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                   :model/User {user-id :id} {}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/Card {sandbox-card-id :id} {:dataset_query (sql-query)}
                   :model/Sandbox _ {:group_id             group-id
                                     :table_id             (mt/id :venues)
                                     :card_id              sandbox-card-id
                                     :attribute_remappings {}}
                   :model/Card {card-id :id} {:dataset_query (table-query :venues)}]
      (grant-venues! group)
      (let [result (debug :card/query user-id card-id)]
        (testing "the SQL of a rule leaves open whether the question runs"
          (is (= "undecided" (:decision result))))
        (testing "the SQL of the person's rule doesn't make the question a SQL one"
          (is (= [] (-> result :reasons :sql-cards))))
        (testing "so the other tables of the database stay out"
          (is (= #{(mt/id :venues)} (reason-table-ids result)))))
      (testing "and its download follows the query-builder rule"
        (is (= "query-builder" (-> (debug :card/download-data user-id card-id) :reasons :download :kind)))))))

(deftest query-builder-question-with-a-sql-security-rule-lists-what-it-and-its-rules-read-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-model-cleanup [:model/Card]
      (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                     :model/User {user-id :id} {}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                     :model/Card {sql-rule-id :id} {:dataset_query (sql-query)}
                     :model/Card {join-rule-id :id} {:dataset_query (joined-query :categories :id :users)}
                     :model/Sandbox venues-rule {:group_id             group-id
                                                 :table_id             (mt/id :venues)
                                                 :card_id              sql-rule-id
                                                 :attribute_remappings {}}
                     :model/Sandbox categories-rule {:group_id             group-id
                                                     :table_id             (mt/id :categories)
                                                     :card_id              join-rule-id
                                                     :attribute_remappings {}}
                     :model/Card {card-id :id} {:dataset_query (joined-query :venues :category_id :categories)}]
        (met/convert-sandbox! venues-rule)
        (met/convert-sandbox! categories-rule)
        (grant-venues! group)
        (is (= #{(mt/id :venues) (mt/id :categories) (mt/id :users)}
               (reason-table-ids (debug :card/query user-id card-id))))))))

(deftest sql-question-is-never-answered-yes-or-no-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                   :model/User {user-id :id} {}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/Sandbox _ (merge {:group_id group-id :table_id (mt/id :venues) :card_id nil}
                                           (category-sandbox))
                   :model/Collection {collection-id :id :as collection} {}
                   :model/Card {card-id :id} {:collection_id collection-id :dataset_query (sql-query)}]
      (grant-venues! group)
      (perms/set-database-permission! group (mt/id) :perms/create-queries :query-builder-and-native)
      (perms/grant-collection-read-permissions! group collection)
      (is (nil? (run-error user-id card-id)))
      (let [result (debug :card/query user-id card-id)]
        (testing "a run that works isn't called either way"
          (is (= "undecided" (:decision result))))
        (testing "no rows are said to be filtered, though the table is listed with its rule"
          (is (= #{} (:segment result)))
          (is (seq (:sandboxes (table-entry result "Venues"))))))
      (testing "a collection the person can't read still refuses it"
        (perms/revoke-collection-permissions! group collection)
        (is (= "denied" (:decision (debug :card/query user-id card-id))))))))

(deftest sql-download-lists-what-holds-each-group-back-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {low-id :id :as low} {:name "Low"}
                   :model/PermissionsGroup {high-id :id :as high} {:name "High"}
                   :model/User {user-id :id} {}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id low-id}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id high-id}
                   :model/Card source {:dataset_query   (sql-query)
                                       :result_metadata [{:name "ID" :display_name "ID" :base_type :type/Integer}]}
                   :model/Card {on-source-id :id} {:dataset_query (card-query (:id source))}]
      (doseq [group [low high]]
        (perms/set-database-permission! group (mt/id) :perms/download-results :one-million-rows))
      ;; each table gets 1 million rows from some group, and each group is held back by one of them
      (perms/set-table-permission! low (mt/id :venues) :perms/download-results :no)
      (perms/set-table-permission! high (mt/id :categories) :perms/download-results :ten-thousand-rows)
      (testing "the level is the export's own: the best group's lowest table"
        (is (= {:kind   "sql"
                :value  "ten-thousand-rows"
                :groups [{:group-id high-id :group-name "High" :value "ten-thousand-rows" :limiting-table "Categories"}
                         {:group-id       (:id (perms/all-users-group))
                          :group-name     "All Users"
                          :value          "no"
                          :limiting-table nil}
                         {:group-id low-id :group-name "Low" :value "no" :limiting-table "Venues"}]}
               (-> (debug :card/download-data user-id (:id source)) :reasons :download))))
      (testing "a query-builder question on a SQL question follows the SQL rule"
        (is (= "sql" (-> (debug :card/download-data user-id on-source-id) :reasons :download :kind)))))))

(deftest impersonation-reasons-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Analysts"}
                   :model/User {user-id :id} {:login_attributes {"role" "analyst_role"}}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/ConnectionImpersonation _ {:group_id group-id :db_id (mt/id) :attribute "role"}
                   :model/Card {card-id :id} {:dataset_query (table-query :venues)}]
      (grant-venues! group)
      (is (nil? (run-error user-id card-id)))
      (let [result (debug :card/query user-id card-id)]
        (is (= #{"impersonated"} (:segment result)))
        (is (= [{:db-id (mt/id) :db-name "test-data (h2)" :group-id group-id :group-name "Analysts"
                 :attribute "role" :value "analyst_role" :missing? false :enforced? true}]
               (-> result :reasons :impersonations))))
      (testing "without the attribute value, it is listed as not set"
        (t2/update! :model/User :id user-id {:login_attributes {}})
        (is (=? [{:attribute "role" :value nil :missing? true :enforced? true}]
                (-> (debug :card/query user-id card-id) :reasons :impersonations)))))))

(deftest routing-reasons-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                   :model/User {user-id :id} {:login_attributes {"destination" "tenant-a"}}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/DatabaseRouter _ {:database_id (mt/id) :user_attribute "destination"}
                   :model/Card {card-id :id} {:dataset_query (table-query :venues)}]
      (mt/with-temp [:model/Database {destination-id :id} {:router_database_id (mt/id)
                                                           :name               "tenant-a"
                                                           :engine             :h2
                                                           :details            (:details (mt/db))}]
        (grant-venues! group)
        (testing "a person whose attribute names a destination is routed to it"
          (is (nil? (run-error user-id card-id)))
          (let [result (debug :card/query user-id card-id)]
            (is (= #{"routed"} (:segment result)))
            (is (= [{:db-id (mt/id) :db-name "test-data (h2)" :attribute "destination" :value "tenant-a"
                     :status "routed" :destination-id destination-id :destination-name "tenant-a"}]
                   (-> result :reasons :routes)))))
        (testing "with no value, the route lists the attribute as not set"
          (t2/update! :model/User :id user-id {:login_attributes {}})
          (is (=? [{:attribute "destination" :value nil :status "missing-value" :destination-name nil}]
                  (-> (debug :card/query user-id card-id) :reasons :routes))))
        (testing "a value that names no destination is listed with none"
          (t2/update! :model/User :id user-id {:login_attributes {"destination" "nowhere"}})
          (is (=? [{:value "nowhere" :status "no-destination" :destination-name nil}]
                  (-> (debug :card/query user-id card-id) :reasons :routes))))))))

(deftest download-verdict-lists-each-tables-level-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                   :model/User {user-id :id} {}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/Card {card-id :id} {:dataset_query (table-query :venues)}]
      (grant-venues! group)
      (perms/set-table-permission! group (mt/id :venues) :perms/download-results :ten-thousand-rows)
      (let [result (debug :card/download-data user-id card-id)]
        (is (= "limited" (:decision result)))
        (is (= "ten-thousand-rows" (-> (table-entry result "Venues") :download-results :value)))
        (is (= #{"no" "ten-thousand-rows"}
               (set (vals (group-values (:download-results (table-entry result "Venues")))))))
        (testing "with the export's own level"
          (is (= {:kind "query-builder" :value "ten-thousand-rows"}
                 (-> result :reasons :download))))))))

(deftest download-is-denied-with-no-download-permission-row-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                   :model/User {user-id :id} {}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/Card {card-id :id} {:dataset_query (table-query :venues)}]
      (grant-venues! group)
      (t2/delete! :model/DataPermissions
                  :perm_type :perms/download-results
                  :group_id [:in [group-id (:id (perms/all-users-group))]])
      (testing "the person's export is refused"
        (mt/user-http-request user-id :post 403 (format "card/%d/query/csv" card-id)))
      (testing "and the verdict says so"
        (is (= "denied" (:decision (debug :card/download-data user-id card-id))))))))

(deftest conflicting-policies-are-both-listed-test
  (doseq [{:keys [description second-policy refusal]}
          [{:description   "two groups secure the same table"
            :second-policy :sandbox
            :refusal       #"more than one group table access policy"}
           ;; the first group sees the whole database, so the impersonation isn't enforced, and still conflicts
           {:description   "row and column security with an impersonation another group lifts"
            :second-policy :impersonation
            :refusal       #"Conflicting sandboxing and impersonation"}]]
    (testing description
      (mt/with-no-data-perms-for-all-users!
        (mt/with-temp [:model/PermissionsGroup {first-id :id :as first-group} {:name "Sales"}
                       :model/PermissionsGroup {second-id :id :as second-group} {:name "Analysts"}
                       :model/User {user-id :id} {:login_attributes {"role" "analyst_role" "category" "2"}}
                       :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                       :model/PermissionsGroupMembership _ {:user_id user-id :group_id first-id}
                       :model/PermissionsGroupMembership _ {:user_id user-id :group_id second-id}
                       :model/Sandbox _ (merge {:group_id first-id :table_id (mt/id :venues) :card_id nil}
                                               (category-sandbox))
                       :model/Card {card-id :id} {:dataset_query (table-query :venues)}]
          (grant-venues! first-group)
          (mt/with-temp [(if (= :sandbox second-policy) :model/Sandbox :model/ConnectionImpersonation) _
                         (if (= :sandbox second-policy)
                           (merge {:group_id second-id :table_id (mt/id :venues) :card_id nil} (category-sandbox))
                           {:group_id second-id :db_id (mt/id) :attribute "role"})]
            (when (= :sandbox second-policy)
              (grant-venues! second-group))
            (testing "the run fails for that reason"
              (is (re-find refusal (str (run-failure user-id card-id)))))
            (testing "and the person is told only that it failed"
              (is (= "There was a problem running this query." (run-error user-id card-id))))
            (let [result (debug :card/query user-id card-id)]
              (is (= (if (= :sandbox second-policy) ["Analysts" "Sales"] ["Sales"])
                     (sort (map :group-name (:sandboxes (table-entry result "Venues"))))))
              (is (= (if (= :sandbox second-policy) [] ["Analysts"])
                     (map :group-name (-> result :reasons :impersonations)))))))))))

(deftest dashboard-run-counts-the-cards-the-person-cant-see-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                   :model/User {user-id :id} {}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/Collection {hidden-id :id :as hidden} {}
                   :model/Dashboard {dashboard-id :id} {}
                   :model/Card {venues-id :id} {:dataset_query (table-query :venues)}
                   :model/Card {checkins-id :id} {:dataset_query (table-query :checkins)}
                   :model/Card {hidden-card-id :id} {:collection_id hidden-id :dataset_query (table-query :venues)}
                   :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id :card_id venues-id}]
      (grant-venues! group)
      (perms/set-table-permission! group (mt/id :checkins) :perms/view-data :blocked)
      (perms/revoke-collection-permissions! (perms/all-users-group) hidden)
      (testing "every card allowed"
        (is (=? {:decision "allow", :data {:cards-total 1, :cards-blocked 0}}
                (debug :dashboard/query user-id dashboard-id))))
      (testing "an action button shows none of its model's data, so a blocked model isn't a blocked card"
        (mt/with-temp [:model/Card {model-id :id} {:type :model :dataset_query (table-query :checkins)}
                       :model/Action {action-id :id} {:type :implicit :name "Update" :model_id model-id}
                       :model/DashboardCard _ {:dashboard_id dashboard-id :card_id model-id :action_id action-id}]
          (is (=? {:decision "allow", :data {:cards-total 1, :cards-blocked 0}}
                  (debug :dashboard/query user-id dashboard-id)))))
      (mt/with-temp [:model/DashboardCardSeries _ {:dashboardcard_id dashcard-id :card_id checkins-id}]
        (testing "one card on a blocked table, added as a series: run has no partial answer, only the counts"
          (let [result (debug :dashboard/query user-id dashboard-id)]
            (is (=? {:decision "denied", :data {:cards-total 2, :cards-blocked 1}} result))
            (is (= "blocked" (-> (table-entry result "Checkins") :view-data :value)))
            (is (= "unrestricted" (-> (table-entry result "Venues") :view-data :value)))))
        (testing "a card in a collection they can't read is refused on the dashboard, so it counts as blocked"
          (mt/with-temp [:model/DashboardCard {hidden-dashcard-id :id} {:dashboard_id dashboard-id
                                                                        :card_id      hidden-card-id}]
            (mt/user-http-request user-id :post 403 (format "dashboard/%d/dashcard/%d/card/%d/query"
                                                            dashboard-id hidden-dashcard-id hidden-card-id))
            (is (=? {:decision "denied", :data {:cards-total 3, :cards-blocked 2}}
                    (debug :dashboard/query user-id dashboard-id)))))
        (testing "one card whose run has no answer leaves the dashboard without one, a blocked card or not"
          (mt/with-temp [:model/Card {outer-id :id} {:dataset_query (card-query venues-id)}
                         :model/DashboardCard _ {:dashboard_id dashboard-id :card_id outer-id}]
            (is (=? {:decision "undecided", :data {:cards-total 3, :cards-blocked 1}}
                    (debug :dashboard/query user-id dashboard-id)))))))))

(deftest dashboard-reports-the-data-rules-on-its-cards-tables-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Sales"}
                   :model/User {user-id :id} {:login_attributes {"category" "2" "role" "analyst" "destination" "a"}}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/Sandbox _ (merge {:group_id group-id :table_id (mt/id :venues) :card_id nil}
                                           (category-sandbox))
                   :model/ConnectionImpersonation _ {:group_id group-id :db_id (mt/id) :attribute "role"}
                   :model/DatabaseRouter _ {:database_id (mt/id) :user_attribute "destination"}
                   :model/Dashboard {dashboard-id :id} {}
                   :model/Card {builder-id :id} {:dataset_query (table-query :venues)}
                   :model/Card {sql-id :id} {:name "Venues in SQL" :dataset_query (sql-query)}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id builder-id}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id sql-id}]
      (grant-venues! group)
      (let [result (debug :dashboard/query user-id dashboard-id)]
        (testing "row and column security, connection impersonation and database routing are all listed"
          (is (=? [{:filters [{:attribute "category" :value "2"}]}]
                  (:sandboxes (table-entry result "Venues"))))
          (is (=? [{:attribute "role" :value "analyst"}] (-> result :reasons :impersonations)))
          (is (=? [{:attribute "destination" :value "a"}] (-> result :reasons :routes))))
        (testing "the SQL card is named, and every table of its database is listed"
          (is (= ["Venues in SQL"] (map :name (-> result :reasons :sql-cards))))
          (is (= (active-test-data-table-ids) (reason-table-ids result))))))))

(deftest dashboard-downloads-are-listed-per-question-and-per-sql-database-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Sales"}
                   :model/User {user-id :id} {}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/Collection {hidden-id :id :as hidden} {}
                   :model/Dashboard {dashboard-id :id} {}
                   :model/Card {venues-id :id} {:name "Venue list" :dataset_query (table-query :venues)}
                   :model/Card {hidden-card-id :id} {:name          "Hidden venues"
                                                     :collection_id hidden-id
                                                     :dataset_query (table-query :venues)}
                   :model/Card {sql-id :id} {:dataset_query (sql-query)}
                   :model/Card {other-sql-id :id} {:dataset_query (sql-query)}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id venues-id}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id hidden-card-id}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id sql-id}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id other-sql-id}]
      (grant-venues! group)
      (perms/set-database-permission! group (mt/id) :perms/download-results :one-million-rows)
      (perms/set-table-permission! group (mt/id :categories) :perms/download-results :ten-thousand-rows)
      (perms/revoke-collection-permissions! (perms/all-users-group) hidden)
      (is (= {:cards     [{:card-id   venues-id
                           :name      "Venue list"
                           :value     "one-million-rows"
                           :table-ids [(mt/id :venues)]}
                          ;; a card they can't read exports nothing, whatever its tables allow
                          {:card-id hidden-card-id :name "Hidden venues" :value "no" :table-ids [(mt/id :venues)]}]
              :databases [{:db-id  (mt/id)
                           :cards  2
                           :value  "ten-thousand-rows"
                           :groups [{:group-id       group-id
                                     :group-name     "Sales"
                                     :value          "ten-thousand-rows"
                                     :limiting-table "Categories"}
                                    {:group-id       (:id (perms/all-users-group))
                                     :group-name     "All Users"
                                     :value          "no"
                                     :limiting-table nil}]}]}
             (-> (debug :dashboard/query user-id dashboard-id) :reasons :downloads))))))

(deftest collection-access-verdict-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                 :model/User {user-id :id} {}
                 :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                 :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                 :model/Collection {collection-id :id :as collection} {}]
    (perms/revoke-collection-permissions! (perms/all-users-group) collection)
    (let [answer (fn [id]
                   (let [{:keys [decision reasons]} (debug :collection/read user-id id)]
                     [decision (-> reasons :collection :value)]))]
      (testing "no access"
        (is (= ["denied" "none"] (answer collection-id))))
      (testing "view"
        (perms/grant-collection-read-permissions! group collection)
        (is (= ["allow" "view"] (answer collection-id))))
      (testing "curate"
        (perms/grant-collection-readwrite-permissions! group collection)
        (is (= ["allow" "curate"] (answer collection-id))))
      (testing "their own personal collection, which no group gives"
        (is (= ["allow" "curate"] (answer (:id (collection/user->personal-collection user-id))))))
      (testing "someone else's personal collection"
        (is (= ["denied" "none"] (answer (:id (collection/user->personal-collection (mt/user->id :lucky))))))))))

(deftest root-collection-access-verdict-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Sales"}
                   :model/User {user-id :id} {}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}]
      (let [answer (fn []
                     (let [{:keys [decision reasons]} (debug :collection/read user-id "root")]
                       [decision (-> reasons :collection :value) (group-values (:collection reasons))]))]
        (testing "no access, as the person's own read of it says"
          (is (= ["denied" "none" {"All Users" "none" "Sales" "none"}] (answer)))
          (mt/user-http-request user-id :get 403 "collection/root"))
        (testing "view"
          (perms/grant-collection-read-permissions! group collection.root/root-collection)
          (is (= ["allow" "view" {"All Users" "none" "Sales" "view"}] (answer)))
          (is (false? (:can_write (mt/user-http-request user-id :get 200 "collection/root")))))
        (testing "curate"
          (perms/grant-collection-readwrite-permissions! group collection.root/root-collection)
          (is (= ["allow" "curate" {"All Users" "none" "Sales" "curate"}] (answer)))
          (is (true? (:can_write (mt/user-http-request user-id :get 200 "collection/root")))))))))

(deftest group-with-baseline-combines-view-data-as-for-a-person-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup group {:name "Legacy"}]
      (perms/set-table-permission! group (mt/id :venues) :perms/view-data :legacy-no-self-service)
      (perms/set-table-permission! (perms/all-users-group) (mt/id :venues) :perms/view-data :blocked)
      (testing "a blocked View data of All Users overrides a legacy View data of the group"
        (is (=? {:effective     {:view-data {(mt/id :venues) :legacy-no-self-service}}
                 :with-baseline {:view-data {(mt/id :venues) :blocked}}}
                (reasons/single-table-reasons {:group group} (mt/id :venues))))
        (is (= :blocked (get-in (reasons/database-reasons {:group group} (mt/id))
                                [:with-baseline :view-data (mt/id :venues)]))))
      (testing "but not an unrestricted View data of the group"
        (perms/set-table-permission! group (mt/id :venues) :perms/view-data :unrestricted)
        (is (=? {:effective     {:view-data {(mt/id :venues) :unrestricted}}
                 :with-baseline {:view-data {(mt/id :venues) :unrestricted}}}
                (reasons/single-table-reasons {:group group} (mt/id :venues))))))))

(deftest group-with-baseline-without-a-row-agrees-with-enforcement-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Legacy"}
                   :model/User {user-id :id} {}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}]
      (perms/set-table-permission! group (mt/id :venues) :perms/view-data :legacy-no-self-service)
      ;; All Users has no View data row on the Database. The permission functions cannot make this state.
      (t2/delete! :model/DataPermissions :group_id (u/the-id (perms/all-users-group)) :perm_type :perms/view-data
                  :db_id (mt/id))
      (let [person (get (perms/table-permissions-for-user (perms/user-info user-id) :perms/view-data
                                                          {(mt/id :venues) (mt/id)})
                        (mt/id :venues))]
        (testing "a missing View data row of All Users does not block the group's legacy View data"
          (is (= :legacy-no-self-service person))
          (is (=? {:effective     {:view-data {(mt/id :venues) :legacy-no-self-service}}
                   :with-baseline {:view-data {(mt/id :venues) person}}}
                  (reasons/single-table-reasons {:group group} (mt/id :venues))))
          (is (= person (get-in (reasons/database-reasons {:group group} (mt/id))
                                [:with-baseline :view-data (mt/id :venues)]))))))))

(deftest group-native-answer-agrees-with-enforcement-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Native"}
                   :model/User {user-id :id} {}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}]
      (perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
      (perms/set-database-permission! group (mt/id) :perms/create-queries :query-builder-and-native)
      (let [person-native? #(request/with-current-user user-id
                              (contains? (query-perms/native-query-database-ids [(mt/id)]) (mt/id)))
            group-native   #(:native? (reasons/database-reasons {:group group} (mt/id)))]
        (testing "a Database-level grant gives the SQL editor, to the group and to its member"
          (is (true? (person-native?)))
          (is (= {:value true :with-baseline true} (group-native))))
        (testing "a Table with a lower grant closes it for both"
          (perms/set-table-permission! group (mt/id :venues) :perms/create-queries :query-builder)
          (is (false? (person-native?)))
          (is (= {:value false :with-baseline false} (group-native))))
        (testing "a Table with no row of the group, as for a Table that a sync adds later, is left out by both"
          ;; Table-level rows that give native queries on every Table but one, which has no row. The permission
          ;; functions cannot make this state: Tenants makes it for All tenant users when a sync adds a Table.
          (let [rows (t2/select :model/DataPermissions :group_id group-id :perm_type :perms/create-queries)]
            (t2/delete! :model/DataPermissions :group_id group-id :perm_type :perms/create-queries)
            (t2/insert! :model/DataPermissions (for [row   rows
                                                     :when (not= (mt/id :venues) (:table_id row))]
                                                 (-> (into {} row)
                                                     (dissoc :id)
                                                     (assoc :perm_value :query-builder-and-native)))))
          (is (true? (person-native?)))
          (is (= {:value true :with-baseline true} (group-native))))))))

(deftest admin-in-an-impersonated-group-test
  (testing "the connection impersonation of a group is not in effect for an admin in it"
    (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "Analysts"}
                   :model/User {user-id :id} {:is_superuser true}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/ConnectionImpersonation _ {:group_id group-id :db_id (mt/id) :attribute "db_role"}]
      (is (=? {:impersonations [{:group-id group-id :enforced? false}]
               :refusals       empty?}
              (reasons/table-reasons user-id [(mt/id :venues)]))))))

(deftest table-reasons-statement-count-test
  (mt/with-no-data-perms-for-all-users!
    (let [table-ids (t2/select-pks-vec :model/Table :db_id (mt/id) :active true {:order-by [[:id :asc]]})
          counted   (fn [user-id n]
                      (t2/with-call-count [call-count]
                        (reasons/table-reasons user-id (take n table-ids))
                        (call-count)))]
      (mt/with-temp [:model/PermissionsGroup {group-1 :id} {:name "One"}
                     :model/PermissionsGroup {group-2 :id} {:name "Two"}
                     :model/User {user-id :id} {}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-1}]
        (counted user-id 1)
        (testing "the statements do not grow with the Tables"
          (is (= (counted user-id 2) (counted user-id 6))))
        (testing "nor with the groups of the person"
          (let [one-group (counted user-id 4)]
            (t2/insert! :model/PermissionsGroupMembership {:user_id user-id :group_id group-2})
            (is (= one-group (counted user-id 4)))))
        (testing "nor as a superuser"
          (is (= (counted (mt/user->id :crowberto) 2) (counted (mt/user->id :crowberto) 6))))))))

(deftest database-reasons-statement-count-test
  (mt/with-temp [:model/PermissionsGroup group {:name "Counted"}]
    (doseq [[label subject] [["a group" {:group group}] ["a person" {:user-id (mt/user->id :rasta)}]]]
      (testing (str "a check of " label " on a Database reads every Table with a fixed number of statements")
        (let [counted (fn [] (t2/with-call-count [call-count]
                               (reasons/database-reasons subject (mt/id))
                               (call-count)))]
          (counted)
          (let [before (counted)]
            (mt/with-temp [:model/Table _ {:db_id (mt/id) :active true :name "EXTRA_1"}
                           :model/Table _ {:db_id (mt/id) :active true :name "EXTRA_2"}
                           :model/Table _ {:db_id (mt/id) :active true :name "EXTRA_3"}]
              (is (= before (counted))))))))))
