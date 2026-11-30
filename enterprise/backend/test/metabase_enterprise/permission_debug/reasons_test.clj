(ns metabase-enterprise.permission-debug.reasons-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.permission-debug.reasons-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.permission-debug.impl :as permission-debug.impl]
   [metabase.collections.models.collection :as collection]
   [metabase.driver :as driver]
   [metabase.permissions.core :as perms]
   [metabase.request.core :as request]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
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

(defn- problem-types
  [result]
  (map :type (-> result :reasons :problems)))

(defn- run-error
  "Nil when the User with `user-id` can run the question with `card-id`, else what the run says."
  [user-id card-id]
  (let [response (mt/user-http-request user-id :post (format "card/%d/query" card-id))]
    (when-not (= "completed" (:status response))
      (str (or (:error response) response)))))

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
      (testing "and its outcome is allowed"
        (is (= "allowed" (:outcome result))))
      (testing "each group the person is in gives its own value, and the most permissive decides"
        (is (= {"All Users" "none" "Sales" "curate" "Support" "view"}
               (group-values (-> result :reasons :collection))))
        (is (= "curate" (-> result :reasons :collection :value)))
        (is (= ["Sales"] (->> (-> result :reasons :collection :groups) (filter :applies?) (map :group-name)))))
      (testing "a person in no group that grants it can't read it"
        (mt/with-temp [:model/User {other-id :id} {}]
          (let [denied (debug :card/read other-id card-id)]
            (is (= "denied" (:decision denied)))
            (is (= "You don't have permissions to do that." (mt/user-http-request other-id :get 403 (str "card/" card-id))))
            (is (= "denied" (:outcome denied)))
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
                   :model/Sandbox _ (merge {:group_id group-id :table_id (mt/id :venues) :card_id nil} (category-sandbox))
                   :model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
      (grant-venues! group)
      (is (nil? (run-error user-id card-id)))
      (let [result  (debug :card/query user-id card-id)
            venues  (table-entry result "Venues")
            sandbox (first (:sandboxes venues))]
        (testing "the table is reshaped, and the segment says so"
          (is (= #{"sandboxed"} (:segment result)))
          (is (= "reshaped" (:outcome result))))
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

(deftest missing-attribute-is-broken-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                   :model/User {user-id :id} {}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/Sandbox _ (merge {:group_id group-id :table_id (mt/id :venues) :card_id nil} (category-sandbox))
                   :model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
      (grant-venues! group)
      (is (re-find #"requires user attribute" (str (run-error user-id card-id))))
      (let [result (debug :card/query user-id card-id)]
        (is (= "broken" (:outcome result)))
        (is (= [{:type "missing-attribute" :attribute "category" :table-id (mt/id :venues)}]
               (-> result :reasons :problems)))
        (is (= [{:attribute "category" :value nil :column "Venues.Category ID" :missing? true}]
               (-> (table-entry result "Venues") :sandboxes first :filters)))))))

(deftest sandbox-card-joins-in-tables-the-person-is-blocked-on-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                   :model/User {user-id :id} {:login_attributes {"category" "2"}}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/Card {sandbox-card-id :id} {:dataset_query (mt/mbql-query venues
                                                                       {:joins [{:source-table $$categories
                                                                                 :alias        "Categories"
                                                                                 :condition    [:= $category_id &Categories.categories.id]
                                                                                 :fields       :all}]})}
                   :model/Sandbox _ (merge {:group_id group-id :table_id (mt/id :venues) :card_id sandbox-card-id}
                                           (category-sandbox))
                   :model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
      (grant-venues! group)
      (perms/set-table-permission! group (mt/id :categories) :perms/view-data :blocked)
      (is (some? (run-error user-id card-id)))
      (let [result (debug :card/query user-id card-id)]
        (testing "the query is expanded as the person, so the table their policy joins in is checked"
          (is (= "denied" (:decision result)))
          (is (= {"test-data (h2).PUBLIC.CATEGORIES" #{"All Users" (:name (t2/select-one :model/PermissionsGroup :id group-id))}}
                 (-> result :data :blocked-tables)))
          (is (some? (table-entry result "Categories"))))))))

(defn- sql-query []
  (mt/native-query {:query "SELECT * FROM VENUES"}))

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
                   :model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
      (grant-venues! group)
      (let [result (debug :card/query user-id card-id)]
        (testing "the SQL of the person's rule doesn't make the question a SQL one"
          (is (= [] (-> result :reasons :sql-cards))))
        (testing "so the other tables of the database stay out"
          (is (= #{(mt/id :venues)} (reason-table-ids result))))))))

(deftest impersonation-reasons-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Analysts"}
                   :model/User {user-id :id} {:login_attributes {"role" "analyst_role"}}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/ConnectionImpersonation _ {:group_id group-id :db_id (mt/id) :attribute "role"}
                   :model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
      (grant-venues! group)
      (is (nil? (run-error user-id card-id)))
      (let [result (debug :card/query user-id card-id)]
        (is (= #{"impersonated"} (:segment result)))
        (is (= "reshaped" (:outcome result)))
        (is (= [{:db-id (mt/id) :db-name "test-data (h2)" :group-id group-id :group-name "Analysts"
                 :attribute "role" :value "analyst_role" :missing? false :enforced? true}]
               (-> result :reasons :impersonations)))
        (testing "a person without the attribute value is broken"
          (t2/update! :model/User :id user-id {:login_attributes {}})
          (is (re-find #"does not have attribute" (str (run-error user-id card-id))))
          (let [broken (debug :card/query user-id card-id)]
            (is (= "broken" (:outcome broken)))
            (is (= [{:type "missing-attribute" :attribute "role" :db-id (mt/id)}]
                   (-> broken :reasons :problems)))))))))

(deftest routing-reasons-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                   :model/User {user-id :id} {:login_attributes {"destination" "tenant-a"}}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/DatabaseRouter _ {:database_id (mt/id) :user_attribute "destination"}
                   :model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
      (mt/with-temp [:model/Database {destination-id :id} {:router_database_id (mt/id)
                                                           :name               "tenant-a"
                                                           :engine             :h2
                                                           :details            (:details (mt/db))}]
        (do
          (grant-venues! group)
          (testing "a person whose attribute names a destination is routed to it"
            (is (nil? (run-error user-id card-id)))
            (let [result (debug :card/query user-id card-id)]
              (is (= #{"routed"} (:segment result)))
              (is (= "reshaped" (:outcome result)))
              (is (= [{:db-id (mt/id) :db-name "test-data (h2)" :attribute "destination" :value "tenant-a"
                       :status "routed" :destination-id destination-id :destination-name "tenant-a"}]
                     (-> result :reasons :routes)))))
          (testing "a person with no value says every query fails"
            (t2/update! :model/User :id user-id {:login_attributes {}})
            (is (re-find #"Cannot route" (str (run-error user-id card-id))))
            (let [result (debug :card/query user-id card-id)]
              (is (= "broken" (:outcome result)))
              (is (= [{:type "routing-missing-value" :attribute "destination" :db-id (mt/id)}]
                     (-> result :reasons :problems)))))
          (testing "a value that names no destination is broken too"
            (t2/update! :model/User :id user-id {:login_attributes {"destination" "nowhere"}})
            (is (re-find #"No Destination Database" (str (run-error user-id card-id))))
            (is (= [{:type "routing-no-destination" :attribute "destination" :db-id (mt/id)}]
                   (-> (debug :card/query user-id card-id) :reasons :problems)))))))))

(deftest download-verdict-lists-each-tables-level-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                   :model/User {user-id :id} {}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
      (grant-venues! group)
      (perms/set-table-permission! group (mt/id :venues) :perms/download-results :ten-thousand-rows)
      (let [result (debug :card/download-data user-id card-id)]
        (is (= "limited" (:decision result)))
        (is (= "limited" (:outcome result)))
        (is (= "ten-thousand-rows" (-> (table-entry result "Venues") :download-results :value)))
        (is (= #{"no" "ten-thousand-rows"}
               (set (vals (group-values (:download-results (table-entry result "Venues")))))))))))

(deftest download-is-denied-with-no-download-permission-row-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                   :model/User {user-id :id} {}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
      (grant-venues! group)
      (t2/delete! :model/DataPermissions
                  :perm_type :perms/download-results
                  :group_id [:in [group-id (:id (perms/all-users-group))]])
      (testing "the person's export is refused"
        (mt/user-http-request user-id :post 403 (format "card/%d/query/csv" card-id)))
      (testing "and the verdict says so"
        (is (=? {:decision "denied", :outcome "denied"}
                (debug :card/download-data user-id card-id)))))))

;;; The tests below hold the explanation against what happens when the person runs the question.

(deftest invalid-impersonation-role-is-broken-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                   :model/User {user-id :id} {:login_attributes {"role" " "}}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/ConnectionImpersonation _ {:group_id group-id :db_id (mt/id) :attribute "role"}
                   :model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
      (grant-venues! group)
      (is (re-find #"role must be a single non-empty string" (str (run-error user-id card-id))))
      (let [result (debug :card/query user-id card-id)]
        (is (= "broken" (:outcome result)))
        (is (= [{:type  "query-error"
                 :db-id (mt/id)
                 :message "Connection impersonation attribute is invalid: role must be a single non-empty string."}]
               (-> result :reasons :problems)))))))

(deftest impersonation-role-the-warehouse-lacks-is-broken-test
  (mt/test-driver :postgres
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                     :model/User {user-id :id} {:login_attributes {"role" "no_such_role"}}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                     :model/ConnectionImpersonation _ {:group_id group-id :db_id (mt/id) :attribute "role"}
                     :model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
        (grant-venues! group)
        (try
          (is (re-find #"role \"no_such_role\" does not exist" (str (run-error user-id card-id))))
          (let [result (debug :card/query user-id card-id)]
            (is (= "broken" (:outcome result)))
            (is (=? [{:type    "query-error"
                      :db-id   (mt/id)
                      :message #".*role \"no_such_role\" does not exist.*"}]
                    (-> result :reasons :problems))))
          (finally
            ;; the pool holds the connection whose role could not be set
            (driver/notify-database-updated :postgres (mt/db))))))))

(deftest uncoercible-security-attribute-is-broken-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                   :model/User {user-id :id} {:login_attributes {"category" "pizza"}}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/Sandbox _ (merge {:group_id group-id :table_id (mt/id :venues) :card_id nil} (category-sandbox))
                   :model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
      (grant-venues! group)
      (is (re-find #"cannot be coerced" (str (run-error user-id card-id))))
      (let [result (debug :card/query user-id card-id)]
        (is (= "broken" (:outcome result)))
        (is (= ["query-error"] (problem-types result)))
        (is (re-find #"cannot be coerced" (-> result :reasons :problems first :message)))))))

(deftest sql-question-is-not-broken-by-a-security-rule-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                   :model/User {user-id :id} {}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/Sandbox _ (merge {:group_id group-id :table_id (mt/id :venues) :card_id nil} (category-sandbox))
                   :model/Card {card-id :id} {:dataset_query (sql-query)}]
      (grant-venues! group)
      (perms/set-database-permission! group (mt/id) :perms/create-queries :query-builder-and-native)
      (is (nil? (run-error user-id card-id)))
      (let [result (debug :card/query user-id card-id)]
        (is (= "allow" (:decision result)))
        (testing "and the rows aren't filtered, so the answer doesn't say they are"
          (is (= #{} (:segment result)))
          (is (= "allowed" (:outcome result))))
        (is (= [] (-> result :reasons :problems)))))))

(deftest conflicting-policies-are-broken-test
  (doseq [{:keys [description second-policy second-table in-first-group? problem refusal]}
          [{:description   "two groups secure the same table"
            :second-policy :sandbox
            :second-table  :venues
            :problem       "conflicting-sandboxes"
            :refusal       #"more than one group table access policy"}
           {:description     "one group has row and column security and impersonation"
            :second-policy   :impersonation
            :in-first-group? true
            :problem         "sandbox-and-impersonation"
            :refusal         #"Conflicting sandboxing and impersonation"}
           ;; guard: the first group sees the whole database, so the impersonation isn't enforced, and still conflicts
           {:description   "an impersonation another group lifts"
            :second-policy :impersonation
            :problem       "sandbox-and-impersonation"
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
                       :model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
          (grant-venues! first-group)
          (let [policy-group-id (if in-first-group? first-id second-id)]
            (mt/with-temp [(if (= :sandbox second-policy) :model/Sandbox :model/ConnectionImpersonation) _
                           (if (= :sandbox second-policy)
                             (merge {:group_id policy-group-id :table_id (mt/id second-table) :card_id nil}
                                    (category-sandbox))
                             {:group_id policy-group-id :db_id (mt/id) :attribute "role"})]
              (when (= :sandbox second-policy)
                (grant-venues! second-group))
              (is (re-find refusal (str (run-error user-id card-id))))
              (let [result (debug :card/query user-id card-id)]
                (is (= "broken" (:outcome result)))
                (is (= [problem] (problem-types result)))))))))))

(deftest security-rule-on-another-table-conflicts-with-impersonation-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {sandboxed-id :id :as sandboxed} {:name "Sales"}
                   :model/PermissionsGroup {impersonated-id :id} {:name "Analysts"}
                   :model/User {user-id :id} {:login_attributes {"role" "analyst_role" "category" "2"}}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id sandboxed-id}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id impersonated-id}
                   :model/Sandbox _ {:group_id             sandboxed-id
                                     :table_id             (mt/id :checkins)
                                     :card_id              nil
                                     :attribute_remappings {"category" [:dimension
                                                                        [:field (mt/id :checkins :venue_id) nil]]}}
                   :model/ConnectionImpersonation _ {:group_id impersonated-id :db_id (mt/id) :attribute "role"}
                   :model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
      (grant-venues! sandboxed)
      (is (re-find #"Conflicting sandboxing and impersonation" (str (run-error user-id card-id))))
      (let [result (debug :card/query user-id card-id)]
        (is (= "broken" (:outcome result)))
        (is (= [{:type                      "sandbox-and-impersonation"
                 :db-id                     (mt/id)
                 :sandbox-group-names       ["Sales"]
                 :impersonation-group-names ["Analysts"]}]
               (-> result :reasons :problems)))))))

(deftest only-what-refused-the-query-is-reported-test
  ;; impersonation and routing would both fail; the query processor stops at the first
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                   :model/User {user-id :id} {}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id (:id (perms/all-users-group))}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/ConnectionImpersonation _ {:group_id group-id :db_id (mt/id) :attribute "role"}
                   :model/DatabaseRouter _ {:database_id (mt/id) :user_attribute "destination"}
                   :model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
      (grant-venues! group)
      (let [refused (str (run-error user-id card-id))
            result  (debug :card/query user-id card-id)]
        (is (= "broken" (:outcome result)))
        (is (= [(if (re-find #"Cannot route" refused) "routing-missing-value" "missing-attribute")]
               (problem-types result)))))))
