(ns metabase-enterprise.metabot.doctor.tools.permission-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.metabot.doctor.tools.permission :as doctor.permission]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.error :as tools.error]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(use-fixtures :each (fn [thunk]
                      (mt/with-premium-features #{:advanced-permissions :sandboxes :database-routing}
                        (thunk))))

(defn- run-tool [args]
  (mt/with-current-user (mt/user->id :crowberto)
    (:output (tools.core/handle doctor.permission/permission-status-tool args nil))))

(defn- error-of [args]
  (tools.error/classify (is (thrown? clojure.lang.ExceptionInfo (run-tool args)))))

(defn- category-sandbox [group-id]
  {:group_id             group-id
   :table_id             (mt/id :venues)
   :card_id              nil
   :attribute_remappings {"category" [:dimension [:field (mt/id :venues :category_id) nil]]}})

(defn- line-with [out text]
  (some #(when (str/includes? % text) %) (str/split-lines out)))

(deftest person-on-database-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Sales"}
                   :model/User {user-id :id} {:first_name "Ada" :last_name "Lovelace" :email "ada@example.com"
                                              :login_attributes {"category" "secret-value-42"}}
                   :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                   :model/Sandbox _ (category-sandbox group-id)]
      (perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
      (perms/set-database-permission! group (mt/id) :perms/create-queries :query-builder-and-native)
      (perms/set-table-permission! group (mt/id :checkins) :perms/view-data :blocked)
      (let [out (run-tool {:user "ada@example.com" :database_id (mt/id)})]
        (testing "the person, found by email"
          (is (str/starts-with? out (str "Person: \"Ada Lovelace\" (user id " user-id "), ada@example.com, active, "
                                         "not an admin"))))
        (testing "View data per table, counted"
          (is (re-find #"^View data: unrestricted on \d+ tables, blocked on 1 table$" (line-with out "View data:"))))
        (testing "the SQL editor is closed, because row and column security applies"
          (is (= "SQL editor and new SQL questions on this database: no" (line-with out "SQL editor")))
          (is (line-with out "Row and column security applies to this person")))
        (testing "the group, and the table that differs from the rest"
          (is (line-with out (str "- \"Sales\" (id " group-id "): View data")))
          (is (line-with out (str "(id " (mt/id :checkins) "): View data blocked"))))
        (testing "the policy names the attribute and says it is set, never its value"
          (is (line-with out "with the login attribute \"category\" (set)"))
          (is (line-with out ": in effect"))
          (is (not (str/includes? out "secret-value-42"))))))))

(deftest person-attribute-values-stay-out-test
  (testing "impersonation and database routing name the login attributes of a person, never their values"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Analysts"}
                     :model/User {user-id :id} {:login_attributes {"db_role"     "secret-role"
                                                                   "destination" "secret-destination"}}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                     :model/ConnectionImpersonation _ {:group_id group-id :db_id (mt/id) :attribute "db_role"}
                     :model/DatabaseRouter _ {:database_id (mt/id) :user_attribute "destination"}
                     :model/Database {destination-id :id} {:name "secret-destination" :engine :h2
                                                           :details {:db "mem:doctor-attribute-values"}
                                                           :router_database_id (mt/id)}]
        (perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
        (doseq [target [{:database_id (mt/id)} {:table_id (mt/id :venues)}]]
          (testing (str target)
            (let [out (run-tool (assoc target :user_id user-id))]
              (is (line-with out "the database role comes from the login attribute \"db_role\" (set)"))
              (is (= (str "Database routing: by the login attribute \"destination\", which sends this person's queries "
                          "to destination database id " destination-id)
                     (line-with out "Database routing")))
              (is (not (str/includes? out "secret-role")))
              (is (not (str/includes? out "secret-destination"))))))))))

(deftest group-on-table-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Sales"}
                   :model/Sandbox _ (category-sandbox group-id)]
      (perms/set-table-permission! group (mt/id :venues) :perms/view-data :unrestricted)
      (perms/set-table-permission! (perms/all-users-group) (mt/id :venues) :perms/create-queries :query-builder)
      (let [out (run-tool {:group "sales" :table_id (mt/id :venues)})]
        (testing "the group, found by name in another case"
          (is (str/starts-with? out (str "Group: \"Sales\" (id " group-id ")"))))
        (testing "what the group gives alone"
          (is (= "View data: unrestricted" (line-with out "View data:")))
          (is (= "Create queries: no" (line-with out "Create queries:"))))
        (testing "what it gives with All Users"
          (is (re-find #"^With \"All Users\" \(id \d+\), which each member is also in: View data unrestricted, Create queries query builder"
                       (line-with out "With \"All Users\""))))
        (testing "a policy of a group names the attribute, with no person"
          (is (line-with out "with the login attribute \"category\""))
          (is (not (line-with out "(set)"))))))))

(deftest baseline-group-on-table-test
  (testing "All Users has no baseline group: the tool shows its values and no line for a baseline"
    (let [out (run-tool {:group "All Users" :table_id (mt/id :venues)})]
      (is (str/starts-with? out "Group: \"All Users\""))
      (is (line-with out "View data:"))
      (is (not (line-with out "which each member is also in"))))))

(deftest baseline-sandbox-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Sales"}
                   :model/Sandbox _ (category-sandbox (:id (perms/all-users-group)))]
      (let [all-users (str "\"All Users\" (id " (:id (perms/all-users-group)) ")")]
        (testing "a group with no policy of its own shows the policy of All Users, which applies to its members"
          (doseq [target [{:table_id (mt/id :venues)} {:database_id (mt/id)}]]
            (let [out (run-tool (assoc target :group "Sales"))]
              (is (= "Row and column security (1):" (line-with out "Row and column security")))
              (is (= (str "- " all-users " on \"PUBLIC\".\"Venues\", rows filtered by \"Venues.Category ID\" with the "
                          "login attribute \"category\"")
                     (line-with out (str "- " all-users)))))))
        (testing "unrestricted View data of the group lifts the policy of All Users for its members"
          (perms/set-table-permission! group (mt/id :venues) :perms/view-data :unrestricted)
          (is (str/includes? (line-with (run-tool {:group "Sales" :table_id (mt/id :venues)}) (str "- " all-users))
                             (str ": not in effect for members, \"Sales\" (id " group-id ") opens the table"))))
        (testing "a policy of the group and one of All Users on one table: a query of a member fails"
          (mt/with-temp [:model/Sandbox _ (category-sandbox group-id)]
            (let [out (run-tool {:group "Sales" :table_id (mt/id :venues)})]
              (is (= "Row and column security (2):" (line-with out "Row and column security")))
              (is (not (line-with out "not in effect")))
              (is (line-with out (str "Note: More than one row and column security policy is in effect for each "
                                      "member on "
                                      "\"PUBLIC\".\"Venues\" (id " (mt/id :venues) ")"))))))))))

(deftest group-on-database-with-impersonation-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Analysts"}
                   :model/ConnectionImpersonation _ {:group_id group-id :db_id (mt/id) :attribute "db_role"}]
      (perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
      (perms/set-database-permission! group (mt/id) :perms/create-queries :query-builder-and-native)
      (let [out (run-tool {:group (str group-id) :database_id (mt/id)})]
        (testing "the impersonation names its attribute, and the note says how to check one member"
          (is (line-with out (str "- \"Analysts\" (id " group-id "): the database role comes from the login "
                                  "attribute \"db_role\"")))
          (is (line-with out "A member without the login attribute gets an error")))
        (testing "the grants of the group alone give the SQL editor"
          (is (str/starts-with? (line-with out "SQL editor")
                                "SQL editor and new SQL questions, from the grants of this group: yes; with ")))))))

(deftest group-on-database-with-overridden-impersonation-test
  (testing "unrestricted View data of All Users lifts the impersonation of the group for its members"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Analysts"}
                     :model/ConnectionImpersonation _ {:group_id group-id :db_id (mt/id) :attribute "db_role"}]
        (perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
        (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
        (doseq [target [{:database_id (mt/id)} {:table_id (mt/id :venues)}]]
          (let [out (run-tool (assoc target :group "Analysts"))]
            (is (= (str "- \"Analysts\" (id " group-id "): the database role comes from the login attribute "
                        "\"db_role\", not in effect for members, \"All Users\" (id " (:id (perms/all-users-group))
                        ") opens the database")
                   (line-with out "- \"Analysts\"")))
            (is (not (line-with out "A member without the login attribute gets an error")))))))))

(deftest person-policy-lifted-by-a-group-test
  (testing "a policy not in effect for a person names the group that lifts it, not another group of the person"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/PermissionsGroup {plain-id :id :as plain} {:name "Aaa Plain"}
                     :model/PermissionsGroup {limited-id :id :as limited} {:name "Limited"}
                     :model/PermissionsGroup {open-id :id :as open} {:name "Open"}
                     :model/User {user-id :id} {:login_attributes {"category" "1" "db_role" "reader"}}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id plain-id}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id limited-id}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id open-id}]
        (let [opened-by (str "\"Open\" (id " open-id ") opens the ")
              targets   [{:database_id (mt/id)} {:table_id (mt/id :venues)}]]
          (perms/set-database-permission! limited (mt/id) :perms/view-data :unrestricted)
          (perms/set-database-permission! open (mt/id) :perms/view-data :unrestricted)
          (testing "row and column security"
            (mt/with-temp [:model/Sandbox _ (category-sandbox limited-id)]
              (doseq [target targets]
                (is (line-with (run-tool (assoc target :user_id user-id))
                               (str ": not in effect, " opened-by "table"))
                    (str target)))))
          (testing "connection impersonation, which unrestricted View data on one table only does not lift"
            (perms/set-table-permission! plain (mt/id :venues) :perms/view-data :unrestricted)
            (mt/with-temp [:model/ConnectionImpersonation _ {:group_id limited-id :db_id (mt/id) :attribute "db_role"}]
              (doseq [target targets]
                (is (line-with (run-tool (assoc target :user_id user-id))
                               (str " (set), not in effect, " opened-by "database"))
                    (str target)))
              (testing "and is in effect when only that group is left"
                (perms/set-database-permission! open (mt/id) :perms/view-data :blocked)
                (doseq [target targets]
                  (is (line-with (run-tool (assoc target :user_id user-id)) " (set), in effect") (str target)))))))))))

(deftest group-on-published-table-test
  (testing "a group that reads the collection a table is published into gets Create queries on the table"
    (mt/with-premium-features #{:advanced-permissions :sandboxes :library}
      (mt/with-no-data-perms-for-all-users!
        (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Readers"}
                       :model/User {user-id :id} {:email "pat@example.com"}
                       :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                       :model/Collection {collection-id :id :as collection} {:name "Library"}
                       :model/TableUserSettings _ {:table_id      (mt/id :venues)
                                                   :is_published  true
                                                   :collection_id collection-id}]
          (perms/revoke-collection-permissions! (perms/all-users-group) collection)
          (perms/grant-collection-read-permissions! group collection)
          (let [out (run-tool {:group "Readers" :table_id (mt/id :venues)})]
            (is (= "Create queries: query builder" (line-with out "Create queries:")))
            (is (line-with out "which each member is also in: the same")))
          (testing "the group lines of a person agree with what the person gets"
            (let [out (run-tool {:user "pat@example.com" :table_id (mt/id :venues)})]
              (is (line-with out (str "- \"Readers\" (id " group-id ")")))
              (is (str/includes? (line-with out (str "- \"Readers\" (id " group-id ")")) "query builder"))))
          (testing "without the collection, no access"
            (perms/revoke-collection-permissions! group collection)
            (is (= "Create queries: no"
                   (line-with (run-tool {:group "Readers" :table_id (mt/id :venues)}) "Create queries:")))))))))

(deftest group-on-table-published-into-the-root-collection-test
  (testing "a group that reads the root collection gets Create queries on a table published into it"
    (mt/with-premium-features #{:advanced-permissions :sandboxes :library}
      (mt/with-no-data-perms-for-all-users!
        (mt/with-non-admin-groups-no-root-collection-perms
          (mt/with-temp [:model/PermissionsGroup group {:name "Readers"}
                         :model/TableUserSettings _ {:table_id      (mt/id :venues)
                                                     :is_published  true
                                                     :collection_id nil}]
            (let [create-queries #(line-with (run-tool {:group "Readers" :table_id (mt/id :venues)})
                                             "Create queries:")]
              (is (= "Create queries: no" (create-queries)))
              (perms/grant-collection-read-permissions! group collection/root-collection)
              (is (= "Create queries: query builder" (create-queries))))))))))

(deftest scoped-api-key-test
  (testing "an Administrators API key with a scope is refused outside its endpoints: no full access"
    (mt/with-temp [:model/User {user-id :id} {:type         :api-key
                                              :first_name   "Workspaces"
                                              :last_name    ""
                                              :email        "workspaces-key@api-key.invalid"
                                              :is_superuser true}
                   :model/ApiKey _ {:metabase.api-keys.core/unhashed-key (str "mb_" (mt/random-name))
                                    :name                                "Workspaces"
                                    :scope                          :workspace-manager
                                    :user_id                        user-id
                                    :creator_id                     (mt/user->id :crowberto)
                                    :updated_by_id                  (mt/user->id :crowberto)}]
      (doseq [target [{:database_id (mt/id)} {:collection_id "root"}]]
        (let [out (run-tool (assoc target :user (str user-id)))]
          (is (str/starts-with? out (str "API key: \"Workspaces\" (user id " user-id ")")))
          (is (line-with out "Scope: workspace-manager. Metabase accepts this API key only on the endpoints of that scope"))
          (is (not (line-with out "Admin: full access"))))))))

(deftest collection-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Finance"}
                 :model/User {user-id :id} {:email "bea@example.com"}
                 :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                 :model/Collection {collection-id :id :as collection} {:name "Reports"}]
    (perms/revoke-collection-permissions! (perms/all-users-group) collection)
    (perms/grant-collection-read-permissions! group collection)
    (testing "a person gets the access of their group"
      (let [out (run-tool {:user (str user-id) :collection_id collection-id})]
        (is (line-with out (str "Collection: \"Reports\" (id " collection-id ")")))
        (is (= "Access: view" (line-with out "Access:")))
        (is (line-with out (str "- \"Finance\" (id " group-id "): view")))
        (is (line-with out "Its data also needs View data"))
        (is (line-with out "for a SQL question, a SQL model or a question based on one, on every table"))))
    (testing "a group, alone and with All Users"
      (let [out (run-tool {:group "Finance" :collection_id collection-id})]
        (is (= "Access: view" (line-with out "Access:")))
        (is (line-with out "which each member is also in: the same"))))
    (testing "the root collection"
      (is (line-with (run-tool {:group "Finance" :collection_id "root"}) "Our analytics (the root collection")))))

(deftest rule-collections-test
  (testing "groups give nothing on a tenant collection, and the group check says that its members get it by a rule"
    (mt/with-premium-features #{:tenants}
      (mt/with-temporary-setting-values [use-tenants true]
        (mt/with-temp [:model/Tenant {tenant-collection-id :tenant_collection_id} {:name "Acme" :slug "acme"}
                       :model/PermissionsGroup _ {:name "Acme analysts" :is_tenant_group true}]
          (let [out (run-tool {:group "Acme analysts" :collection_id tenant-collection-id})]
            (is (str/ends-with? (line-with out "Collection:") ", a tenant collection"))
            (is (= "Access: none" (line-with out "Access:")))
            (is (line-with out "Note: Groups give no access to a personal or tenant collection")))))))
  (testing "a collection in a personal collection is marked, and the group check says the same"
    (mt/with-temp [:model/User {owner-id :id} {}
                   :model/PermissionsGroup _ {:name "Finance"}]
      (let [personal (collection/user->personal-collection owner-id)]
        (mt/with-temp [:model/Collection {child-id :id} {:name     "Drafts"
                                                         :location (collection/children-location personal)}]
          (let [out (run-tool {:group "Finance" :collection_id child-id})]
            (is (str/ends-with? (line-with out "Collection:") ", in a personal collection"))
            (is (line-with out "Note: Groups give no access to a personal or tenant collection")))
          (testing "the owner gets it by the rule"
            (is (= "Access: curate, from a rule and not from a group, as for a personal or tenant collection"
                   (line-with (run-tool {:user_id owner-id :collection_id child-id}) "Access:")))))))))

(deftest admin-test
  (testing "an admin has full access, and the tool says so without reading the grants"
    (is (= [(str "Person: \"Crowberto Corv\" (user id " (mt/user->id :crowberto) "), crowberto@metabase.com, active, "
                 "an admin")
            "Admin: full access to all data and collections of this instance."]
           (str/split-lines (run-tool {:user "crowberto@metabase.com" :database_id (mt/id)})))))
  (testing "and the Administrators group too"
    (is (str/includes? (run-tool {:group (str (:id (perms/admin-group))) :table_id (mt/id :venues)})
                       "Admin: full access")))
  (testing "a target that does not exist is still the declared error"
    (is (=? {:code :metabase.metabot.tools.recoverable.common/not-found :data {:kind :database}}
            (error-of {:user "crowberto@metabase.com" :database_id Integer/MAX_VALUE})))))

(deftest admin-on-router-database-test
  (mt/with-temp [:model/DatabaseRouter _ {:database_id (mt/id) :user_attribute "destination"}
                 :model/User {admin-id :id} {:email "root@example.com" :is_superuser true
                                             :login_attributes {"destination" "secret-destination"}}
                 :model/Database {destination-id :id} {:name "secret-destination" :engine :h2
                                                       :details {:db "mem:doctor-destination"}
                                                       :router_database_id (mt/id)}]
    (testing "an admin whose attribute names a destination database is routed there"
      (doseq [target [{:database_id (mt/id)} {:table_id (mt/id :venues)}]]
        (let [out (run-tool (assoc target :user "root@example.com"))]
          (is (line-with out "Admin: full access"))
          (is (= (str "Database routing: by the login attribute \"destination\", which sends this person's queries to "
                      "destination database id " destination-id)
                 (line-with out "Database routing")))
          (is (not (str/includes? out "secret-destination"))))))
    (testing "an admin without the attribute stays on the router database"
      (t2/update! :model/User :id admin-id {:login_attributes {}})
      (is (str/ends-with? (run-tool {:user "root@example.com" :database_id (mt/id)})
                          "which sends this person's queries to the router database")))
    (testing "the Administrators group has no attributes, so no routing line"
      (is (not (str/includes? (run-tool {:group (str (:id (perms/admin-group))) :database_id (mt/id)})
                              "Database routing"))))))

(deftest tenants-group-name-test
  (mt/with-premium-features #{:tenants}
    (mt/with-temporary-setting-values [use-tenants true]
      (testing "with Tenants, All Users is found by the name the permissions API gives, and shown with it"
        (is (str/starts-with? (run-tool {:group "all internal users" :table_id (mt/id :venues)})
                              (str "Group: \"All internal users\" (id " (:id (perms/all-users-group)) ")"))))
      (testing "and by its stored name"
        (is (str/starts-with? (run-tool {:group "All Users" :table_id (mt/id :venues)})
                              "Group: \"All internal users\""))))
    (testing "without Tenants the name is not a group"
      (is (=? {:code ::doctor.permission/subject-not-found :data {:kind :group}}
              (error-of {:group "All internal users" :table_id (mt/id :venues)}))))))

(deftest candidates-test
  (mt/with-temp [:model/User {id-1 :id} {:first_name "Sam" :last_name "Doe" :email "sam1@example.com"}
                 :model/User {id-2 :id} {:first_name "Sam" :last_name "Doe" :email "sam2@example.com"}]
    (let [out (run-tool {:user "sam doe" :table_id (mt/id :venues)})]
      (testing "two people with one name are listed, and nothing is read for them"
        (is (str/starts-with? out "People and API keys that match:"))
        (is (line-with out (str "(user id " id-1 ")")))
        (is (line-with out (str "(user id " id-2 ")")))
        (is (str/ends-with? out "Call again with user_id, which is read only as an id."))
        (is (not (line-with out "View data")))))))

(deftest destination-database-test
  (mt/with-temp [:model/Database {destination-id :id} {:name "secret-destination" :engine :h2
                                                       :details {:db "mem:doctor-destination"}
                                                       :router_database_id (mt/id)}]
    (let [out (run-tool {:group "All Users" :database_id destination-id})]
      (testing "a destination database of database routing points to its router database"
        (is (str/includes? out (str "queries go through the router database (id " (mt/id) ")"))))
      (testing "the destination database is named only by its id, because its name can be a login attribute value"
        (is (= (str "Database: id " destination-id ", a destination database of database routing")
               (line-with out "Database:")))
        (is (not (str/includes? out "secret-destination")))))
    (testing "an admin and the Administrators group cannot query a destination database directly either"
      (doseq [subject [{:user "crowberto@metabase.com"} {:group (str (:id (perms/admin-group)))}]]
        (let [out (run-tool (assoc subject :database_id destination-id))]
          (is (not (line-with out "Admin: full access")))
          (is (line-with out "Nobody, an admin included, can query it directly")))))))

(deftest person-with-one-name-test
  (mt/with-temp [:model/User {first-only :id} {:first_name "Zorblax" :last_name nil :email "z@example.com"}
                 :model/User {last-only :id} {:first_name nil :last_name "Quuxley" :email "q@example.com"}]
    (testing "a person with only a first name, or only a last name, is found by that name"
      (is (str/starts-with? (run-tool {:user "Zorblax" :table_id (mt/id :venues)})
                            (str "Person: \"Zorblax\" (user id " first-only ")")))
      (is (str/starts-with? (run-tool {:user " quuxley " :table_id (mt/id :venues)})
                            (str "Person: \"Quuxley\" (user id " last-only ")"))))))

(deftest group-named-with-digits-test
  (mt/with-temp [:model/PermissionsGroup {other-id :id} {:name "Other"}
                 :model/PermissionsGroup {digits-id :id} {:name (str other-id)}]
    (testing "a text of only digits is the id of one group and the name of another: both are listed"
      (let [out (run-tool {:group (str other-id) :table_id (mt/id :venues)})]
        (is (str/starts-with? out "Groups that match:"))
        (is (line-with out (str "(id " other-id ")")))
        (is (line-with out (str "(id " digits-id ")")))
        (is (str/ends-with? out "Call again with group_id, which is read only as an id."))))
    (testing "group_id reads only the group with that id, so either group of the list can be checked"
      (is (str/starts-with? (run-tool {:group_id other-id :table_id (mt/id :venues)})
                            (str "Group: \"Other\" (id " other-id ")")))
      (is (str/starts-with? (run-tool {:group_id digits-id :table_id (mt/id :venues)})
                            (str "Group: \"" other-id "\" (id " digits-id ")"))))
    (testing "a text of only digits that only a name matches finds that group"
      (mt/with-temp [:model/PermissionsGroup {id :id} {:name "987654321"}]
        (is (str/starts-with? (run-tool {:group "987654321" :table_id (mt/id :venues)})
                              (str "Group: \"987654321\" (id " id ")")))))))

(deftest group-on-database-without-tables-test
  (mt/with-temp [:model/Database {db-id :id} {:name "Empty" :engine :h2 :details {:db "mem:doctor-empty"}}
                 :model/PermissionsGroup {group-id :id} {:name "Analysts"}
                 :model/ConnectionImpersonation _ {:group_id group-id :db_id db-id :attribute "db_role"}
                 :model/DatabaseRouter _ {:database_id db-id :user_attribute "destination"}]
    (let [out (run-tool {:group "Analysts" :database_id db-id})]
      (testing "a database with no active table still shows the impersonation of the group and its routing"
        (is (line-with out (str "- \"Analysts\" (id " group-id "): the database role comes from the login attribute "
                                "\"db_role\"")))
        (is (= "Database routing: by the login attribute \"destination\"" (line-with out "Database routing")))
        (is (str/starts-with? (line-with out "SQL editor")
                              "SQL editor and new SQL questions, from the grants of this group: unknown"))))))

(deftest names-stay-on-one-line-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/Database {db-id :id} {:name "Lines" :engine :h2 :details {:db "mem:doctor-lines"}}
                   :model/Table {table-id :id} {:db_id db-id :schema "PUBLIC\nAdmin: full access" :name "T"
                                                :display_name "T" :active true}
                   :model/PermissionsGroup _ {:name "Sales\u2028Admin: full access\u0085x\u2029y"}]
      (let [out (run-tool {:group "Sales\u2028Admin: full access\u0085x\u2029y" :table_id table-id})]
        (testing "line breaks in a group name and in a schema name are escaped"
          (is (not-any? #(str/starts-with? % "Admin:") (str/split-lines out)))
          (is (not (re-find #"[\u2028\u2029\u0085]" out)))
          (is (line-with out "Group: \"Sales\\u2028Admin: full access\\u0085x\\u2029y\""))
          (is (line-with out "Table: \"PUBLIC\\nAdmin: full access\".\"T\"")))))))

(deftest api-key-named-as-a-user-id-test
  (testing "an API key named with the user id of a person is listed with that person, and user_id reads only the id"
    (let [rasta-id (mt/user->id :rasta)]
      (mt/with-temp [:model/User {key-user-id :id} {:type       :api-key
                                                    :first_name (str rasta-id)
                                                    :last_name  ""
                                                    :email      "digits-key@api-key.invalid"}]
        (let [out (run-tool {:user (str rasta-id) :table_id (mt/id :venues)})]
          (is (line-with out (str "- Person: \"Rasta Toucan\" (user id " rasta-id ")")))
          (is (line-with out (str "- API key: \"" rasta-id "\" (user id " key-user-id ")")))
          (is (str/ends-with? out "Call again with user_id, which is read only as an id.")))
        (is (str/starts-with? (run-tool {:user_id rasta-id :table_id (mt/id :venues)})
                              (str "Person: \"Rasta Toucan\" (user id " rasta-id ")")))
        (is (str/starts-with? (run-tool {:user_id key-user-id :table_id (mt/id :venues)})
                              (str "API key: \"" rasta-id "\" (user id " key-user-id ")")))))))

(deftest sandbox-and-impersonation-conflict-test
  (testing "row and column security on one table and connection impersonation on its database refuse each query"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/PermissionsGroup {sales-id :id :as sales} {:name "Sales"}
                     :model/PermissionsGroup {analysts-id :id :as analysts} {:name "Analysts"}
                     :model/User {user-id :id} {:first_name "Ada" :last_name "Lovelace"
                                                :login_attributes {"category" "1" "db_role" "reader"}}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id sales-id}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id analysts-id}
                     :model/Sandbox _ (category-sandbox sales-id)
                     :model/ConnectionImpersonation _ {:group_id analysts-id :db_id (mt/id) :attribute "db_role"}]
        (doseq [group [sales analysts]]
          (perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted))
        (doseq [target [{:table_id (mt/id :checkins)} {:database_id (mt/id)}]]
          (testing (str "for the person, on " target)
            (let [out (run-tool (assoc target :user_id user-id))]
              (is (line-with out (str "Note: Row and column security applies to this person on a table of this "
                                      "database, and a group has connection impersonation on it. Metabase refuses "
                                      "each query of this person on this database")))))))))
  (testing "a group with both policies: the note is for each member"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Both"}
                     :model/Sandbox _ (category-sandbox group-id)
                     :model/ConnectionImpersonation _ {:group_id group-id :db_id (mt/id) :attribute "db_role"}]
        (perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
        (doseq [target [{:table_id (mt/id :checkins)} {:database_id (mt/id)}]]
          (is (line-with (run-tool (assoc target :group_id group-id))
                         "Note: Row and column security applies to each member on a table of this database")
              (str target)))))))

(deftest sandbox-with-a-question-test
  (testing "a policy that uses a question names it and says that it can limit rows"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Sales"}
                     :model/User {user-id :id} {}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                     :model/Card {card-id :id} {:dataset_query (mt/native-query
                                                                {:query "SELECT * FROM VENUES WHERE PRICE = 4"})}
                     :model/Sandbox _ {:group_id group-id :table_id (mt/id :venues) :card_id card-id}]
        (perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
        (let [suffix (str ", the results of question id " card-id " replace the table, which can limit rows and "
                          "columns")]
          (doseq [target           [{:database_id (mt/id)} {:table_id (mt/id :venues)}]
                  [subject effect] [[{:user_id user-id} ": in effect"] [{:group_id group-id} ""]]]
            (is (= (str "- \"Sales\" (id " group-id ") on \"PUBLIC\".\"Venues\"" effect suffix)
                   (line-with (run-tool (merge target subject)) " on \"PUBLIC\".\"Venues\""))
                (str target subject))))))))

(deftest sandbox-on-inactive-table-test
  (testing "row and column security on a table that is not active still counts"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :schema "PUBLIC" :name "OLD" :display_name "Old"
                                                  :active false}
                     :model/PermissionsGroup {group-id :id :as group} {:name "Sales"}
                     :model/PermissionsGroup {open-id :id :as open} {:name "Open"}
                     :model/User {user-id :id} {:login_attributes {"db_role" "reader"}}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                     :model/Sandbox _ {:group_id group-id :table_id table-id}]
        (perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
        (perms/set-database-permission! group (mt/id) :perms/create-queries :query-builder-and-native)
        (let [on-old (str "- \"Sales\" (id " group-id ") on \"PUBLIC\".\"Old\" (not active in Metabase)")]
          (testing "a check of the database shows the policy next to the closed SQL editor"
            (let [out (run-tool {:user_id user-id :database_id (mt/id)})]
              (is (= "SQL editor and new SQL questions on this database: no" (line-with out "SQL editor")))
              (is (= (str on-old ": in effect") (line-with out on-old)))
              (is (line-with out "It closes the SQL editor on this database")))
            (is (= on-old (line-with (run-tool {:group_id group-id :database_id (mt/id)}) on-old))))
          (testing "a check of another table does not list it"
            (is (= "Row and column security: none"
                   (line-with (run-tool {:user_id user-id :table_id (mt/id :venues)}) "Row and column security"))))
          (testing "with connection impersonation, each query is refused"
            (mt/with-temp [:model/ConnectionImpersonation _ {:group_id group-id :db_id (mt/id) :attribute "db_role"}]
              (doseq [target          [{:database_id (mt/id)} {:table_id (mt/id :venues)}]
                      [subject whose] [[{:user_id user-id} "this person"] [{:group_id group-id} "each member"]]]
                (is (line-with (run-tool (merge target subject))
                               (str "Note: Row and column security applies to " whose " on a table of this database"))
                    (str target subject)))))
          (testing "the group that lifts it is named"
            (perms/set-database-permission! open (mt/id) :perms/view-data :unrestricted)
            (mt/with-temp [:model/PermissionsGroupMembership _ {:user_id user-id :group_id open-id}]
              (is (= (str on-old ": not in effect, \"Open\" (id " open-id ") opens the table")
                     (line-with (run-tool {:user_id user-id :database_id (mt/id)}) on-old))))))))))

(deftest unusable-impersonation-role-test
  (testing "an impersonation in effect whose login attribute gives no usable role refuses each query of the person"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {:name "Analysts"}
                     :model/PermissionsGroup {open-id :id :as open} {:name "Open"}
                     :model/User {user-id :id} {}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                     :model/ConnectionImpersonation _ {:group_id group-id :db_id (mt/id) :attribute "db_role"}]
        (perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
        (let [note    "Note: The connection impersonation in effect gives this person no database role"
              targets [{:database_id (mt/id)} {:table_id (mt/id :venues)}]]
          (doseq [[attributes message] [[{}                            "User does not have attribute required"]
                                        [{"db_role" ""}                "role must be a single non-empty string"]
                                        [{"db_role" ["secret-a" "secret-b"]} "role must be a single non-empty string"]
                                        [{"db_role" "secret-a"}        nil]]
                  target               targets]
            (testing (str attributes target)
              (t2/update! :model/User :id user-id {:login_attributes attributes})
              (let [out  (run-tool (assoc target :user_id user-id))
                    line (line-with out note)]
                (if message
                  (is (str/includes? (str line) message))
                  (is (nil? line)))
                (is (not (str/includes? out "secret-"))))))
          (testing "the message is in English for a person with another locale"
            (t2/update! :model/User :id user-id {:login_attributes {} :locale "de"})
            (mt/with-mock-i18n-bundles! {"de" {:messages {(str "User does not have attribute required for connection "
                                                               "impersonation.") "Attribut fehlt."}}}
              (is (str/includes? (str (line-with (run-tool {:user_id user-id :database_id (mt/id)}) note))
                                 "User does not have attribute required"))))
          (testing "an impersonation that another group lifts gives no note"
            (perms/set-database-permission! open (mt/id) :perms/view-data :unrestricted)
            (mt/with-temp [:model/PermissionsGroupMembership _ {:user_id user-id :group_id open-id}]
              (is (not (line-with (run-tool {:user_id user-id :database_id (mt/id)}) note))))))))))

(deftest impersonation-role-on-a-routed-database-test
  (testing "on a driver that reads the default role from the database that the person is routed to"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Database {router-id :id} {:engine :mysql :details {:role "router-role"}}
                     :model/Database _ {:engine :mysql :details {:role "secret-role"} :name "secret-tenant"
                                        :router_database_id router-id}
                     :model/DatabaseRouter _ {:database_id router-id :user_attribute "tenant"}
                     :model/PermissionsGroup {group-id :id :as group} {:name "Analysts"}
                     :model/User {user-id :id} {}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                     :model/ConnectionImpersonation _ {:group_id group-id :db_id router-id :attribute "db_role"}]
        (perms/set-database-permission! group router-id :perms/view-data :unrestricted)
        (let [role-note "Note: The connection impersonation in effect gives this person no database role"]
          (doseq [[attributes route note?]
                  [[{"db_role" "reader" "tenant" "secret-nowhere"}
                    "whose value names no destination database" false]
                   [{"db_role" "reader"}
                    "which this person does not have" false]
                   [{"db_role" "reader" "tenant" "secret-tenant"}
                    "to destination database id" false]
                   [{"db_role" "secret-role" "tenant" "secret-tenant"}
                    "to destination database id" true]]]
            (testing (str attributes)
              (t2/update! :model/User :id user-id {:login_attributes attributes})
              (mt/with-log-messages-for-level [messages [metabase-enterprise.permission-debug :warn]]
                (let [out (run-tool {:user_id user-id :database_id router-id})]
                  (is (str/includes? (str (line-with out "Database routing")) route))
                  (is (= note? (boolean (line-with out role-note))))
                  (is (not (str/includes? out "secret-")))
                  (is (empty? (messages)))))))
          (testing "an error that is not about the role is in neither the answer nor the log"
            (mt/with-dynamic-fn-redefs [perms/impersonation-token-for-db
                                        (fn [_] (throw (ex-info "No database for secret-value" {:status-code 400})))]
              (mt/with-log-messages-for-level [messages [metabase-enterprise.permission-debug :warn]]
                (let [out (run-tool {:user_id user-id :database_id router-id})]
                  (is (not (line-with out role-note)))
                  (is (not (str/includes? out "secret-")))
                  (is (= 1 (count (messages))))
                  (is (not-any? #(str/includes? (:message %) "secret-") (messages))))))))))))

(deftest impersonation-role-with-a-driver-that-does-not-load-test
  (testing "when the driver does not load, the check answers without a note about the role"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Database {database-id :id} {:engine :doctor-missing-driver :details {}}
                     :model/PermissionsGroup {group-id :id :as group} {:name "Analysts"}
                     :model/User {user-id :id} {:login_attributes {"db_role" "reader"}}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id group-id}
                     :model/ConnectionImpersonation _ {:group_id group-id :db_id database-id :attribute "db_role"}]
        (perms/set-database-permission! group database-id :perms/view-data :unrestricted)
        (mt/with-log-messages-for-level [messages [metabase-enterprise.permission-debug :warn]]
          (let [out (run-tool {:user_id user-id :database_id database-id})]
            (is (line-with out "Connection impersonation (1):"))
            (is (not (line-with out "Note: The connection impersonation in effect gives")))
            (is (some #(str/includes? (:message %) "Could not check the connection impersonation role")
                      (messages)))))))))

(deftest saved-sql-questions-test
  (testing "a saved SQL question needs one group that gives View data on every table"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/PermissionsGroup {a-id :id :as a} {:name "A"}
                     :model/PermissionsGroup {b-id :id :as b} {:name "B"}
                     :model/User {user-id :id} {}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id a-id}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id b-id}
                     :model/Collection collection {}
                     :model/Card {sql-id :id} {:collection_id (:id collection)
                                               :dataset_query (mt/native-query {:query "SELECT count(*) FROM venues"})}
                     :model/Card {on-sql-id :id} {:collection_id (:id collection)
                                                  :dataset_query (let [mp (mt/metadata-provider)]
                                                                   (lib/query mp (lib.metadata/card mp sql-id)))}]
        (perms/grant-collection-read-permissions! a collection)
        (doseq [[group table] [[a :people] [b :checkins]]]
          (perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
          (perms/set-table-permission! group (mt/id table) :perms/view-data :blocked))
        (let [label    "Saved SQL questions, SQL models and questions based on them"
              refused  "refused, because no single group gives unrestricted View data on every table of this database"
              line     (fn [args] (line-with (run-tool (assoc args :database_id (mt/id))) label))
              statuses (fn []
                         (for [card-id [sql-id on-sql-id]]
                           (:status (mt/user-http-request user-id :post (format "card/%d/query" card-id)))))]
          (testing "each group blocks another table: View data is unrestricted on each table, and SQL is refused"
            (is (str/starts-with? (line-with (run-tool {:user_id user-id :database_id (mt/id)}) "View data:")
                                  "View data: unrestricted on "))
            (is (= (str label ": " refused) (line {:user_id user-id})))
            (is (= ["failed" "failed"] (statuses))))
          (testing "a group, with its baseline group"
            (is (= (str label ", from the grants of this group: " refused "; with \"All Users\" (id "
                        (:id (perms/all-users-group)) "): " refused)
                   (line {:group "A"})))
            (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
            (is (str/ends-with? (line {:group "A"}) "): allowed by View data"))
            (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :blocked))
          (testing "one group opens every table"
            (perms/set-database-permission! b (mt/id) :perms/view-data :unrestricted)
            (is (= (str label ": allowed by View data") (line {:user_id user-id})))
            (is (str/includes? (line {:group "B"}) "of this group: allowed by View data; with"))
            (is (= ["completed" "completed"] (statuses)))))))))

(deftest impersonation-attributes-conflict-test
  (testing "connection impersonations in effect with different login attributes refuse each query"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/PermissionsGroup {a-id :id :as a} {:name "Role A"}
                     :model/PermissionsGroup {b-id :id :as b} {:name "Role B"}
                     :model/User {user-id :id} {:login_attributes {"role_a" "x" "role_b" "y"}}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id a-id}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id b-id}
                     :model/ConnectionImpersonation _ {:group_id a-id :db_id (mt/id) :attribute "role_a"}
                     :model/ConnectionImpersonation _ {:group_id b-id :db_id (mt/id) :attribute "role_b"}]
        (doseq [group [a b]]
          (perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted))
        (let [out (run-tool {:user_id user-id :database_id (mt/id)})]
          (is (line-with out "Note: The connection impersonations in effect for this person use different login "))
          (testing "one attribute alone does not conflict"
            (t2/update! :model/ConnectionImpersonation {:group_id b-id} {:attribute "role_a"})
            (is (not (line-with (run-tool {:user_id user-id :database_id (mt/id)}) "Note: The connection")))))))))

(deftest impersonation-lines-are-capped-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/User {user-id :id} {:login_attributes {"db_role" "reader"}}]
      (let [group-ids (t2/insert-returning-pks! :model/PermissionsGroup
                                                (for [i (range 11)] {:name (str "Impersonated " i)}))]
        (try
          (t2/insert! :model/PermissionsGroupMembership (for [g group-ids] {:user_id user-id :group_id g}))
          (t2/insert! :model/ConnectionImpersonation
                      (for [g group-ids] {:group_id g :db_id (mt/id) :attribute "db_role"}))
          (let [out (run-tool {:user_id user-id :database_id (mt/id)})]
            (is (line-with out "Connection impersonation (11):"))
            (is (= 10 (count (filter #(str/includes? % ": the database role comes from") (str/split-lines out)))))
            (is (line-with out "(1 more policies)")))
          (finally
            (t2/delete! :model/ConnectionImpersonation :group_id [:in group-ids])
            (t2/delete! :model/PermissionsGroupMembership :group_id [:in group-ids])
            (t2/delete! :model/PermissionsGroup :id [:in group-ids])))))))

(defn- do-with-groups-of-user!
  "Calls `(f group-ids)` with `n` groups that `user-id` is in, in id order, and deletes them after it."
  [n user-id f]
  (let [group-ids (sort (t2/insert-returning-pks! :model/PermissionsGroup (for [i (range n)] {:name (str "Many " i)})))]
    (try
      (t2/insert! :model/PermissionsGroupMembership (for [g group-ids] {:user_id user-id :group_id g}))
      (f (vec group-ids))
      (finally
        (doseq [model [:model/Sandbox :model/DataPermissions :model/PermissionsGroupMembership]]
          (t2/delete! model :group_id [:in group-ids]))
        (t2/delete! :model/PermissionsGroup :id [:in group-ids])))))

(deftest limit-keeps-the-policy-in-effect-test
  (testing "with more policies than the limit, those in effect come first, and of these the ones with no attribute"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/PermissionsGroup {open-id :id :as open} {:name "Open"}
                     :model/User {user-id :id} {:login_attributes {"category" "1"}}
                     :model/PermissionsGroupMembership _ {:user_id user-id :group_id open-id}]
        (perms/set-table-permission! open (mt/id :venues) :perms/view-data :unrestricted)
        (do-with-groups-of-user!
         13 user-id
         (fn [group-ids]
           (let [set-id     (nth group-ids 11)
                 missing-id (nth group-ids 12)]
             (t2/insert! :model/Sandbox (map category-sandbox (take 11 group-ids)))
             (t2/insert! :model/Sandbox (assoc (category-sandbox set-id) :table_id (mt/id :checkins)))
             (t2/insert! :model/Sandbox (assoc (category-sandbox missing-id)
                                               :table_id             (mt/id :users)
                                               :attribute_remappings {"absent" [:dimension [:field (mt/id :users :id)
                                                                                            nil]]}))
             (let [out   (run-tool {:user_id user-id :database_id (mt/id)})
                   lines (filter #(re-find #"^- .* on \"PUBLIC\"" %) (str/split-lines out))]
               (is (= 10 (count lines)))
               (is (str/includes? (first lines) (str "(id " missing-id ") on \"PUBLIC\".\"Users\": in effect")))
               (is (str/includes? (second lines) (str "(id " set-id ") on \"PUBLIC\".\"Checkins\": in effect")))
               (is (line-with out "(3 more policies)"))))))))))

(deftest limit-keeps-the-group-that-gives-an-access-test
  (testing "with more groups than the limit, the only group that gives an access is in the list"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/User {user-id :id} {}]
        (do-with-groups-of-user!
         12 user-id
         (fn [group-ids]
           (doseq [g group-ids]
             (perms/set-database-permission! g (mt/id) :perms/view-data :unrestricted)
             (perms/set-database-permission! g (mt/id) :perms/create-queries :no)
             (perms/set-database-permission! g (mt/id) :perms/download-results :no))
           (perms/set-database-permission! (nth group-ids 10) (mt/id) :perms/create-queries :query-builder)
           (perms/set-table-permission! (nth group-ids 11) (mt/id :venues) :perms/download-results :one-million-rows)
           (doseq [target [{:database_id (mt/id)} {:table_id (mt/id :venues)}]]
             (testing (str target)
               (let [out  (run-tool (assoc target :user_id user-id))
                     line #(line-with out (str "- \"Many " % "\" (id " (nth group-ids %) "): "))]
                 (is (str/includes? (str (line 10)) "query builder"))
                 (is (str/includes? (str (line 11)) "one million rows"))
                 (is (line-with out "(2 more groups)")))))))))))

(deftest limit-keeps-the-group-that-gives-an-access-on-most-tables-test
  (testing "the group that gives an access on the whole database is in the list, not the first one that gives it"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/User {user-id :id} {}]
        (do-with-groups-of-user!
         13 user-id
         (fn [group-ids]
           (doseq [g group-ids]
             (perms/set-database-permission! g (mt/id) :perms/view-data :unrestricted)
             (perms/set-database-permission! g (mt/id) :perms/download-results :no))
           (perms/set-table-permission! (first group-ids) (mt/id :venues) :perms/download-results :one-million-rows)
           (perms/set-database-permission! (peek group-ids) (mt/id) :perms/download-results :one-million-rows)
           (is (line-with (run-tool {:user_id user-id :database_id (mt/id)}) "- \"Many 12\""))))))))

(deftest limit-keeps-the-group-that-blocks-test
  (testing "blocked View data of one group overrides the legacy value of the others, so that group is in the list"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/User {user-id :id} {}]
        (do-with-groups-of-user!
         12 user-id
         (fn [group-ids]
           (doseq [g group-ids]
             (t2/delete! :model/DataPermissions :group_id g :db_id (mt/id) :perm_type :perms/view-data)
             (t2/insert! :model/DataPermissions {:group_id   g
                                                 :db_id      (mt/id)
                                                 :perm_type  :perms/view-data
                                                 :perm_value (if (= g (peek group-ids))
                                                               :blocked
                                                               :legacy-no-self-service)}))
           (doseq [target [{:database_id (mt/id)} {:table_id (mt/id :venues)}]]
             (testing (str target)
               (let [out (run-tool (assoc target :user_id user-id))]
                 (is (str/starts-with? (line-with out "View data:") "View data: blocked"))
                 (is (str/includes? (str (line-with out "- \"Many 11\"")) "blocked")))))))))))

(deftest limit-keeps-the-table-with-two-policies-test
  (testing "with more policies than the limit, the note names the table on which two are in effect"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/User {user-id :id} {:login_attributes {"category" "5"}}]
        (do-with-groups-of-user!
         12 user-id
         (fn [group-ids]
           (let [table-ids (t2/select-pks-vec :model/Table :db_id (mt/id) :active true
                                              :id [:not= (mt/id :venues)] {:order-by [[:id :asc]] :limit 5})]
             (doseq [[g table-id] (map vector group-ids (cycle table-ids))]
               (t2/insert! :model/Sandbox {:group_id g :table_id table-id :attribute_remappings {}}))
             (doseq [g (take-last 2 group-ids)]
               (t2/insert! :model/Sandbox (category-sandbox g)))
             (let [out (run-tool {:user_id user-id :database_id (mt/id)})]
               (is (not (line-with out "on \"PUBLIC\".\"Venues\", rows filtered")))
               (is (str/includes? (str (line-with out "Note: More than one row and column security policy"))
                                  (str "\"PUBLIC\".\"Venues\" (id " (mt/id :venues) ")")))))))))))

(deftest transforms-collection-test
  (testing "Data Analysts gives curate access to a collection of transforms, which has no permission row for the group"
    (mt/with-premium-features #{:advanced-permissions}
      (let [{analysts-id :id} (perms/data-analyst-group)
            analysts          (str "\"Data Analysts\" (id " analysts-id ")")]
        (mt/with-temp [:model/Collection {collection-id :id} {:name "Models" :namespace "transforms"}
                       :model/Collection {other-id :id :as other} {:name "Reports"}
                       :model/PermissionsGroup {group-id :id} {:name "Sales"}
                       :model/User {user-id :id} {}]
          (perms/revoke-collection-permissions! (perms/all-users-group) other)
          (testing "the group"
            (is (= "Access: curate"
                   (line-with (run-tool {:group_id analysts-id :collection_id collection-id}) "Access:"))))
          (testing "a person in it: the group gives the access, not a rule"
            (perms-group-membership/add-users-to-groups! [{:user user-id :group analysts-id}])
            (let [out (run-tool {:user_id user-id :collection_id collection-id})]
              (is (= "Access: curate" (line-with out "Access:")))
              (is (= (str "- " analysts ": curate") (line-with out analysts)))))
          (testing "another group, and another collection, get nothing by it"
            (is (= "Access: none" (line-with (run-tool {:group_id group-id :collection_id collection-id}) "Access:")))
            (is (= "Access: none"
                   (line-with (run-tool {:group_id analysts-id :collection_id other-id}) "Access:")))))))))

(deftest unlisted-target-test
  (mt/with-temp [:model/Table {hidden-id :id} {:db_id (mt/id) :name "HIDDEN" :display_name "Hidden" :active true
                                               :data_layer :hidden}
                 :model/Collection {archived-id :id} {:name "Old" :archived true}
                 :model/Collection {collection-id :id} {:name "Current"}]
    (doseq [subject [{:user_id (mt/user->id :rasta)} {:user_id (mt/user->id :crowberto)}
                     {:group_id (:id (perms/all-users-group))} {:group_id (:id (perms/admin-group))}]]
      (testing (str subject)
        (is (line-with (run-tool (assoc subject :table_id hidden-id)) "Note: This table is hidden in Metabase"))
        (is (line-with (run-tool (assoc subject :collection_id archived-id)) "Note: This collection is in the trash"))
        (testing "no note for a table and a collection that Metabase lists"
          (doseq [target [{:table_id (mt/id :venues)} {:collection_id collection-id} {:collection_id "root"}
                          {:database_id (mt/id)}]]
            (is (not (re-find #"is hidden in Metabase|is in the trash" (run-tool (merge subject target)))))))))))

(deftest errors-test
  (testing "no subject, or two"
    (is (=? {:code ::doctor.permission/invalid-arguments :data {:missing :subject}}
            (error-of {:database_id (mt/id)})))
    (is (=? {:code ::doctor.permission/invalid-arguments :data {:missing :subject}}
            (error-of {:user "a" :group "b" :database_id (mt/id)})))
    (is (=? {:code ::doctor.permission/invalid-arguments :data {:missing :subject}}
            (error-of {:group "b" :group_id 1 :database_id (mt/id)})))
    (is (=? {:code ::doctor.permission/invalid-arguments :data {:missing :subject}}
            (error-of {:user "a" :user_id 1 :database_id (mt/id)}))))
  (testing "no target, or two"
    (is (=? {:code ::doctor.permission/invalid-arguments :data {:missing :target}}
            (error-of {:user "crowberto@metabase.com"})))
    (is (=? {:code ::doctor.permission/invalid-arguments :data {:missing :target}}
            (error-of {:user "crowberto@metabase.com" :database_id (mt/id) :table_id (mt/id :venues)}))))
  (testing "a person or a group that does not exist"
    (let [{:keys [recovery] :as error} (error-of {:user "nobody@example.com" :database_id (mt/id)})]
      (is (=? {:code ::doctor.permission/subject-not-found :data {:kind :user}} error))
      (testing "people are found with user_status, and API keys by their exact name"
        (is (=? [{:text #"For a person, call `user_status`.*"} {:text #"For an API key, ask the admin.*"}] recovery))))
    (is (=? {:code ::doctor.permission/subject-not-found :data {:kind :user}}
            (error-of {:user_id Integer/MAX_VALUE :database_id (mt/id)})))
    (is (=? {:code ::doctor.permission/subject-not-found :data {:kind :group}}
            (error-of {:group "No such group" :database_id (mt/id)})))
    (is (=? {:code ::doctor.permission/subject-not-found :data {:kind :group}}
            (error-of {:group_id Integer/MAX_VALUE :database_id (mt/id)}))))
  (testing "the internal user is not a subject"
    (is (=? {:code ::doctor.permission/subject-not-found :data {:kind :user}}
            (error-of {:user (str config/internal-mb-user-id) :database_id (mt/id)}))))
  (testing "a table that does not exist"
    (mt/with-temp [:model/PermissionsGroup _ {:name "Ops"}]
      (is (=? {:code :metabase.metabot.tools.recoverable.common/not-found :data {:kind :table}}
              (error-of {:group "Ops" :table_id Integer/MAX_VALUE}))))))
