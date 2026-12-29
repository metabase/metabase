(ns metabase-enterprise.mcp.v2.tools.access-rules-test
  "How the v2 query tools treat a user whose access rules cannot be applied."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase.lib.core :as lib]
   [metabase.mcp.v2.queries :as v2.queries]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.tools.query]
   [metabase.mcp.v2.tools.visualize]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- error-text [{:keys [result]}]
  (when (:isError result)
    (-> result :content first :text)))

;; not ^:parallel: changes the shared data permissions
(deftest sql-handles-need-an-impersonation-attribute-test
  (mt/with-premium-features #{:advanced-permissions}
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/ConnectionImpersonation _ {:db_id     (mt/id)
                                                       :group_id  (:id (perms/all-users-group))
                                                       :attribute "db_role"}]
        (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
        (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :query-builder-and-native)
        (mt/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:login_attributes {}}
          (mt/with-model-cleanup [:model/McpQueryHandle]
            (mt/with-test-user :rasta
              (let [sid    (str (random-uuid))
                    handle (v2.queries/mint-query-handle!
                            sid (mt/user->id :rasta)
                            (v2.queries/encode-serialized-query
                             (lib/prepare-for-serialization (lib/native-query (mt/metadata-provider) "SELECT 1 AS N"))))
                    count-handles #(t2/count :model/McpQueryHandle)
                    before (count-handles)]
                (doseq [[tool scope args] [["execute_sql" "agent:sql:run" {:database_id   (mt/id)
                                                                           :sql           "SELECT 1 AS N"
                                                                           :validate_only true}]
                                           ["visualize_query" "agent:query:run" {:query_handle handle}]]]
                  (testing tool
                    (let [text (error-text (registry/call-tool #{scope} sid tool args {:supports-mcp-ui? true}))]
                      (is (str/starts-with? (str text) "An access rule on data that this query reads cannot be applied"))
                      (is (not (str/includes? (str text) "db_role"))))))
                (is (= before (count-handles)) "no handle is minted")))))))))
