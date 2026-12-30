(ns metabase-enterprise.metabot.tools.construct-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [metabase-enterprise.sandbox.test-util :as sandbox.tu]
   [metabase-enterprise.test :as met]
   [metabase.api-scope.core :as api-scope]
   [metabase.api.common :as api]
   [metabase.audit-app.core :as audit]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.metadata-perms :as metabot.perms]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.test-util :as test-util]
   [metabase.metabot.tools :as tools]
   [metabase.metabot.tools.construct :as construct]
   [metabase.metabot.tools.shared.content-store :as shared.content-store]
   [metabase.metabot.tools.slackbot-query :as slackbot-query]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.query-processor :as qp]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.log.capture :as log.capture]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- sandbox-query [table fields]
  (let [mp (mt/metadata-provider)]
    (lib/with-fields (lib/query mp (lib.metadata/table mp (mt/id table)))
      (mapv #(lib.metadata/field mp (mt/id table %)) fields))))

(defn- source-field-query [key-table key-column target-table]
  (let [db (t2/select-one-fn :name :model/Database :id (mt/id))
        field #(vector db "PUBLIC" %1 %2)]
    {:lib/type "mbql/query"
     :stages [{:lib/type "mbql.stage/mbql" :source-table [db "PUBLIC" "CHECKINS"]
               :aggregation [["count" {}]]
               :breakout [["field" {:source-field (field key-table key-column)} (field target-table "NAME")]]}]}))

(defn- assert-private-field-error! [key-table key-column target-table hidden-texts]
  (let [build! #(construct/execute-representations-query (source-field-query key-table key-column target-table))
        error (try (build!) (catch clojure.lang.ExceptionInfo e e))]
    (is (= :wrong-source-field (:error (ex-data error))))
    (doseq [hidden-text hidden-texts]
      (is (not (str/includes? (or (ex-message error) "") hidden-text)))
      (is (not (str/includes? (pr-str (ex-data error)) hidden-text))))
    (mt/with-dynamic-fn-redefs [construct/assert-source-fields-reach-their-tables! identity]
      (let [query (get-in (build!) [:structured-output :query])]
        (is (map? query))
        (is (thrown? Exception (qp/process-query query)))))))

(deftest source-field-errors-respect-column-sandboxes-test
  (sandbox.tu/with-gtaps! {:gtaps {:checkins {:query (sandbox-query :checkins [:id :date])}}}
    (doseq [table [:users :categories]]
      (perms/set-table-permission! &group (mt/id table) :perms/create-queries :query-builder))
    (mt/with-temp-vals-in-db :model/Database (mt/id) {:name "Sandbox check-ins"}
      (let [table-id (mt/id :checkins)
            allowed (get (metabot.perms/sandbox-restricted-fields #{table-id}) table-id)]
        (is (= #{(mt/id :checkins :id) (mt/id :checkins :date)} allowed))
        (is (= #{table-id (mt/id :users)} (metabot.perms/queryable-table-ids #{table-id (mt/id :users)}))))
      (testing "the direct hint never names a hidden candidate key"
        (assert-private-field-error! "CHECKINS" "DATE" "USERS" ["USER_ID"]))
      (testing "the error does not export or confirm an authored hidden key"
        (assert-private-field-error! "CHECKINS" "USER_ID" "CATEGORIES" ["USER_ID"])))))

(deftest source-field-errors-respect-intermediate-column-sandboxes-test
  (sandbox.tu/with-gtaps! {:gtaps {:venues {:query (sandbox-query :venues [:id :name])}}}
    (doseq [table [:checkins :categories]]
      (perms/set-table-permission! &group (mt/id table) :perms/create-queries :query-builder))
    (mt/with-temp-vals-in-db :model/Database (mt/id) {:name "Sandbox venues"}
      (assert-private-field-error! "CHECKINS" "VENUE_ID" "CATEGORIES" ["has a foreign key to"]))))

(deftest source-field-errors-respect-target-column-sandboxes-test
  (sandbox.tu/with-gtaps! {:gtaps {:categories {:query (sandbox-query :categories [:id])}}}
    (doseq [table [:checkins :venues]]
      (perms/set-table-permission! &group (mt/id table) :perms/create-queries :query-builder))
    (mt/with-temp-vals-in-db :model/Database (mt/id) {:name "Sandbox categories"}
      (assert-private-field-error! "CHECKINS" "VENUE_ID" "CATEGORIES" ["CATEGORIES" "VENUE_ID"]))))

(deftest source-field-errors-respect-foreign-key-target-sandboxes-test
  (sandbox.tu/with-gtaps! {:gtaps {:venues {:query (sandbox-query :venues [:name :category_id])}}}
    (doseq [table [:checkins :categories]]
      (perms/set-table-permission! &group (mt/id table) :perms/create-queries :query-builder))
    (mt/with-temp-vals-in-db :model/Database (mt/id) {:name "Sandbox venue keys"}
      (assert-private-field-error! "CHECKINS" "VENUE_ID" "CATEGORIES" ["VENUES" "has a foreign key to"]))))

(deftest construct-query-with-native-sandbox-test
  (sandbox.tu/with-gtaps! {:gtaps {:checkins {:query (lib/native-query (mt/metadata-provider) "SELECT * FROM CHECKINS")}}}
    (perms/set-table-permission! &group (mt/id :venues) :perms/create-queries :query-builder)
    (mt/with-temp-vals-in-db :model/Database (mt/id) {:name "Native sandbox"}
      (mt/with-temp-vals-in-db :model/Card (t2/select-one-fn :card_id :model/Sandbox :table_id (mt/id :checkins)
                                                             :group_id (u/the-id &group))
                               {:result_metadata nil}
        (let [card-id (t2/select-one-fn :card_id :model/Sandbox :table_id (mt/id :checkins) :group_id (u/the-id &group))
              card-before (t2/select-one :model/Card :id card-id)
              snapshot #(hash-map :executions (t2/count :model/QueryExecution) :cache (t2/count :model/QueryCache))
              before (snapshot)
              build! #(construct/execute-representations-query (source-field-query "CHECKINS" "VENUE_ID" "VENUES"))
              original-execute qp.pipeline/*execute*
              warehouse (atom [])
              observe-execute (fn [& args]
                                (swap! warehouse conj {:user api/*current-user-id* :admin api/*is-superuser?*})
                                (apply original-execute args))
              control (binding [qp.pipeline/*execute* observe-execute]
                        (mt/with-dynamic-fn-redefs [construct/assert-source-fields-reach-their-tables! identity]
                          (build!)))
              card-after-control (t2/select-one :model/Card :id card-id)
              actual (binding [qp.pipeline/*execute* observe-execute] (build!))]
          (is (nil? (:result_metadata card-before)))
          (is (= card-before card-after-control))
          (is (map? (get-in actual [:structured-output :query])))
          (is (empty? @warehouse) "Construction must not execute warehouse SQL")
          (is (not-any? :admin @warehouse) "Construction must not execute SQL as admin")
          (is (= card-before (t2/select-one :model/Card :id card-id)) "Construction must not write Card metadata")
          (is (= before (snapshot)))
          (let [control-result (qp/process-query (get-in control [:structured-output :query]))
                actual-result (qp/process-query (get-in actual [:structured-output :query]))]
            (is (= :completed (:status actual-result)))
            (is (seq (mt/rows actual-result)))
            (is (= (set (mt/rows control-result)) (set (mt/rows actual-result))))))))))

(defn- count-query [table]
  {:lib/type "mbql/query"
   :stages [{:lib/type "mbql.stage/mbql"
             :source-table ["Metabot sandbox" "PUBLIC" table]
             :aggregation [["count" {}]]}]})

(defn- orders-sandbox-query []
  (let [mp (mt/metadata-provider)]
    (lib/filter (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                (lib/> (lib.metadata/field mp (mt/id :orders :total)) 10))))

(defn- check-access-rules-refusal!
  "Check that both construct tools refuse `query` with the declared access rules error, whose text has none of
  `hidden-texts`."
  [query & hidden-texts]
  (doseq [tool [construct/construct-notebook-query-tool
                slackbot-query/slackbot-construct-notebook-query-tool]]
    (let [{:keys [class code text]} (test-util/tool-failure tool {:query query :reasoning "count venues"})]
      (is (= :recoverable class))
      (is (= :metabase.metabot.tools.recoverable.pipeline/query-access-rules-failed code))
      (doseq [hidden-text hidden-texts]
        (is (not (str/includes? (str text) hidden-text)))))))

(defn- check-sandbox-attribute-refusal! [attributes run-message & hidden-texts]
  (met/with-gtaps! {:gtaps {:venues {:query (let [mp (mt/metadata-provider)]
                                              (lib/query mp (lib.metadata/table mp (mt/id :venues))))
                                     :remappings {:cat ["variable" [:field (mt/id :venues :category_id) nil]]}}}
                    :attributes attributes}
    (t2/update! :model/Database :id (mt/id) {:name "Metabot sandbox"})
    (let [query (count-query "VENUES")]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo run-message
                            (qp/process-query (get-in (construct/execute-representations-query query)
                                                      [:structured-output :query])))
          "precondition: the query processor refuses to run the query")
      (apply check-access-rules-refusal! query hidden-texts))))

(deftest run-query-new-query-reads-sandboxed-rows-test
  (testing "run_query with a new notebook query reads only the rows of the user's sandbox"
    (met/with-gtaps! {:gtaps      {:venues {:remappings {:cat ["variable" [:field (mt/id :venues :category_id) nil]]}}}
                      :attributes {"cat" 50}}
      (t2/update! :model/Database :id (mt/id) {:name "Metabot sandbox"})
      (mt/with-temp [:model/MetabotConversation {conversation-id :id} {:user_id api/*current-user-id*}]
        (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
          (let [mp        (mt/metadata-provider)
                sandboxed (ffirst (mt/rows (qp/process-query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                                 (lib/aggregate (lib/count))))))
                entries   (binding [scope/*current-user-scope* api-scope/unrestricted]
                            (tools/->entries [#'tools/run-query-tool #'tools/construct-notebook-query-tool]
                                             (atom {:conversation-id conversation-id
                                                    :tool-names      #{"run_query" "construct_notebook_query"}})
                                             nil :internal))
                result    ((:fn (get entries "run_query")) {:query (count-query "VENUES")})]
            (is (< sandboxed 100))
            (is (nil? (:error result)))
            (is (str/includes? (:output result) (str "| " sandboxed " |")))))))))

(deftest construct-tools-refuse-missing-sandbox-attribute-test
  (check-sandbox-attribute-refusal! {"something_random" 50} #"Query requires user attribute `cat`" "`cat`"))

(deftest construct-tools-preprocess-sandboxed-queries-test
  (met/with-gtaps! {:gtaps {:orders {:query (orders-sandbox-query)}}}
    (t2/update! :model/Database :id (mt/id) {:name "Metabot sandbox"})
    (let [compilations (atom 0)
          executions   (atom 0)
          query        (count-query "ORDERS")]
      (mt/with-dynamic-fn-redefs [qp.compile/compile-preprocessed (fn [& _]
                                                                    (swap! compilations inc)
                                                                    (throw (ex-info "Unexpected SQL compilation" {})))]
        (binding [qp.pipeline/*execute* (fn [& _]
                                          (swap! executions inc)
                                          (throw (ex-info "Unexpected query execution" {})))]
          (log.capture/with-log-messages-for-level [logs [metabase.metabot.tools.construct :warn]]
            (doseq [tool [construct/construct-notebook-query-tool
                          slackbot-query/slackbot-construct-notebook-query-tool]]
              (let [built (get-in (test-util/call-tool tool {:query query :reasoning "count orders"})
                                  [:structured-output :query])]
                (is (= 1 (lib/stage-count built)))
                (is (= (mt/id :orders) (get-in built [:stages 0 :source-table])))))
            (is (empty? (logs)))))
        (is (zero? @compilations))
        (is (zero? @executions))))))

(deftest construct-tools-refuse-invalid-sandbox-attribute-test
  (check-sandbox-attribute-refusal! {"cat" "secret"} #"User attribute `cat` value `secret` cannot be coerced"
                                    "`cat`" "secret")
  (check-sandbox-attribute-refusal! {"cat" ["1" "2"]} #"User attribute `cat` must be a single value" "`cat`"))

(defn- venues-query []
  {:lib/type "mbql/query"
   :stages   [{:lib/type     "mbql.stage/mbql"
               :source-table [(t2/select-one-fn :name :model/Database :id (mt/id)) "PUBLIC" "VENUES"]}]})

(deftest construct-tools-refuse-bad-routing-attribute-test
  (mt/with-premium-features #{:database-routing}
    (mt/with-temp [:model/DatabaseRouter _ {:database_id (mt/id) :user_attribute "db_name"}]
      (doseq [attributes [{} {"db_name" "secret-slug"}]]
        (mt/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:login_attributes attributes}
          (mt/with-test-user :rasta
            (check-access-rules-refusal! (venues-query) "db_name" "secret-slug")))))))

(deftest construct-tools-refuse-bad-impersonation-attribute-test
  (mt/with-premium-features #{:advanced-permissions}
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/ConnectionImpersonation _ {:db_id     (mt/id)
                                                       :group_id  (:id (perms/all-users-group))
                                                       :attribute "db_role"}]
        (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
        (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :query-builder)
        (doseq [attributes [{} {"db_role" ""}]]
          (mt/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:login_attributes attributes}
            (mt/with-test-user :rasta
              (check-access-rules-refusal! (venues-query) "db_role"))))))))

(deftest construct-tools-refuse-conflicting-access-rules-test
  (testing "two impersonation policies that read different attributes"
    (mt/with-premium-features #{:advanced-permissions}
      (mt/with-no-data-perms-for-all-users!
        (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                       :model/PermissionsGroupMembership _ {:group_id group-id, :user_id (mt/user->id :rasta)}
                       :model/ConnectionImpersonation    _ {:db_id     (mt/id)
                                                            :group_id  (:id (perms/all-users-group))
                                                            :attribute "db_role"}
                       :model/ConnectionImpersonation    _ {:db_id     (mt/id)
                                                            :group_id  group-id
                                                            :attribute "other_role"}]
          (doseq [group [(perms/all-users-group) group-id]]
            (perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
            (perms/set-database-permission! group (mt/id) :perms/create-queries :query-builder))
          (mt/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:login_attributes {"db_role"    "a"
                                                                                        "other_role" "b"}}
            (mt/with-test-user :rasta
              (check-access-rules-refusal! (venues-query) "db_role" "other_role")))))))
  (testing "two sandboxes on one table"
    (met/with-gtaps! {:gtaps {:venues {}}}
      (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                     :model/PermissionsGroupMembership _ {:group_id group-id, :user_id (mt/user->id :rasta)}
                     :model/Sandbox                    _ {:group_id group-id, :table_id (mt/id :venues)}]
        (t2/update! :model/Database :id (mt/id) {:name "Metabot sandbox"})
        (mt/with-test-user :rasta
          (check-access-rules-refusal! (count-query "VENUES") (:email (mt/fetch-user :rasta))))))))

(deftest construct-tools-refuse-mismatched-sandbox-column-test
  (met/with-gtaps! {:gtaps {:venues {:query (lib/native-query (mt/metadata-provider)
                                                              "SELECT ID, 100 AS NAME FROM VENUES")}}}
    (t2/update! :model/Database :id (mt/id) {:name "Metabot sandbox"})
    ;; saving a sandbox checks the column types, so only a card whose metadata is not known yet gets this far
    (mt/with-temp-vals-in-db :model/Card (t2/select-one-fn :card_id :model/Sandbox :table_id (mt/id :venues))
                             {:result_metadata nil}
      (check-access-rules-refusal! (count-query "VENUES") "different types"))))

(deftest construct-tools-refuse-invalid-native-sandbox-parameter-test
  (met/with-gtaps! {:gtaps      {:venues {:query      (-> (lib/native-query
                                                           (mt/metadata-provider)
                                                           "SELECT ID, NAME FROM VENUES WHERE CATEGORY_ID = {{cat}}")
                                                          (lib/with-template-tags
                                                            {"cat" {:name "cat" :display-name "cat" :type :number}}))
                                          :remappings {:cat ["variable" ["template-tag" "cat"]]}}}
                    :attributes {"cat" "secret"}}
    (t2/update! :model/Database :id (mt/id) {:name "Metabot sandbox"})
    (let [card-id (t2/select-one-fn :card_id :model/Sandbox :table_id (mt/id :venues))
          cols    (mt/with-test-user :crowberto
                    (mt/cols (qp/process-query (lib/native-query (mt/metadata-provider)
                                                                 "SELECT ID, NAME FROM VENUES"))))]
      ;; without stored metadata, the sandbox runs its query to find its columns, and that fails first
      (doseq [metadata [nil cols]]
        (testing (if metadata "the sandbox's columns are known" "the sandbox's columns are not known")
          (mt/with-temp-vals-in-db :model/Card card-id {:result_metadata metadata}
            (check-access-rules-refusal! (count-query "VENUES") "cat" "secret")))))))

(deftest construct-tools-refuse-unresolved-native-sandbox-parameter-test
  (doseq [[problem tag remappings] [["two attributes give one variable different values"
                                     {}
                                     {:cat   ["variable" ["template-tag" "cat"]]
                                      :other ["variable" ["template-tag" "cat"]]}]
                                    ["no attribute gives a required variable a value"
                                     {:required true}
                                     {}]]]
    (testing problem
      (met/with-gtaps! {:gtaps      {:venues {:query      (-> (lib/native-query
                                                               (mt/metadata-provider)
                                                               "SELECT ID, NAME FROM VENUES WHERE CATEGORY_ID = {{cat}}")
                                                              (lib/with-template-tags
                                                                {"cat" (merge {:name         "cat"
                                                                               :display-name "cat"
                                                                               :type         :number}
                                                                              tag)}))
                                              :remappings remappings}}
                        :attributes {"cat" "1", "other" "2"}}
        (t2/update! :model/Database :id (mt/id) {:name "Metabot sandbox"})
        (check-access-rules-refusal! (count-query "VENUES") "`cat`" "{{cat}}")))))

(deftest check-query-runnable-refuses-audit-queries-without-their-feature-test
  (mt/with-premium-features #{}
    (mt/with-test-user :crowberto
      (with-redefs [audit/audit-db-id (mt/id)]
        (let [mp (mt/metadata-provider)]
          (is (=? {:agent-error? true, :error :query-access-rules-failed}
                  (try (construct/check-query-runnable! (lib/query mp (lib.metadata/table mp (mt/id :venues))))
                       (catch clojure.lang.ExceptionInfo e (ex-data e))))))))))

(deftest check-query-runnable-refuses-audit-queries-outside-audit-views-test
  (mt/with-premium-features #{:audit-app}
    (mt/with-temp [:model/Collection collection {}]
      (mt/with-test-user :crowberto
        (with-redefs [audit/audit-db-id (mt/id)]
          (mt/with-dynamic-fn-redefs [audit/default-audit-collection (constantly collection)]
            (let [mp (mt/metadata-provider)]
              (doseq [[query message] [[(lib/native-query mp "SELECT 1 AS N")
                                        "Native queries are not allowed on the audit database"]
                                       [(lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                        "Audit queries are only allowed on audit views"]]]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                      (re-pattern (str ".*" message ".*"))
                                      (construct/check-query-runnable! query)))))))))))

(deftest construct-tools-refuse-unparseable-sandbox-date-test
  (met/with-gtaps! {:gtaps      {:checkins {:query      (let [mp (mt/metadata-provider)]
                                                          (lib/query mp (lib.metadata/table mp (mt/id :checkins))))
                                            :remappings {:day ["variable" [:field (mt/id :checkins :date) nil]]}}}
                    :attributes {"day" "secret"}}
    (t2/update! :model/Database :id (mt/id) {:name "Metabot sandbox"})
    (check-access-rules-refusal! (count-query "CHECKINS") "day" "secret")))

(deftest construct-tools-refuse-sandbox-on-nested-question-test
  (testing "a sandbox that needs nested queries is reported as an access rule, not as the user's saved question"
    (met/with-gtaps! {:gtaps {:venues {}}}
      (t2/update! :model/Database :id (mt/id) {:name "Metabot sandbox"})
      (let [mp (mt/metadata-provider)]
        (mt/with-temp [:model/Card {inner-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                       :model/Card {outer-id :id} {:dataset_query (lib/query mp (lib.metadata/card mp inner-id))}]
          (sandbox.tu/do-with-sandbox-card!
           (t2/select-one-pk :model/Sandbox :table_id (mt/id :venues))
           outer-id
           (fn []
             (testing "precondition: the sandbox runs while nested queries are enabled"
               (is (map? (get-in (test-util/call-tool construct/construct-notebook-query-tool
                                                      {:query (count-query "VENUES") :reasoning "count venues"})
                                 [:structured-output :query]))))
             (mt/with-temp-env-var-value! ["MB_ENABLE_NESTED_QUERIES" "false"]
               (check-access-rules-refusal! (count-query "VENUES") "saved question")))))))))

(deftest construct-tools-allow-sandbox-database-failure-test
  (testing "a database failure while a sandbox is applied is not reported as a broken access rule"
    (met/with-gtaps! {:gtaps {:venues {}}}
      (t2/update! :model/Database :id (mt/id) {:name "Metabot sandbox"})
      (let [query      (count-query "VENUES")
            preprocess (mt/original-fn #'qp.preprocess/preprocess)
            depth      (atom 0)]
        (mt/with-dynamic-fn-redefs [qp.preprocess/preprocess (fn [query]
                                                               ;; the second, nested call is the sandbox's own query
                                                               (if (= 2 (swap! depth inc))
                                                                 (throw (java.sql.SQLException. "connection lost"))
                                                                 (preprocess query)))]
          (is (map? (get-in (test-util/call-tool construct/construct-notebook-query-tool
                                                 {:query query :reasoning "count venues"})
                            [:structured-output :query])))
          (is (<= 2 @depth) "precondition: the sandbox's query was preprocessed"))))))

(deftest construct-tools-check-native-sandbox-without-metadata-test
  (met/with-gtaps! {:gtaps {:venues {:query (lib/native-query (mt/metadata-provider) "SELECT ID, NAME FROM VENUES")}}}
    (t2/update! :model/Database :id (mt/id) {:name "Metabot sandbox"})
    (let [card-id (t2/select-one-fn :card_id :model/Sandbox :table_id (mt/id :venues))]
      (testing "SQL that refers to a missing saved question is a broken access rule"
        (mt/with-temp-vals-in-db :model/Card card-id
                                 {:dataset_query   (lib/native-query (mt/metadata-provider)
                                                                     (format "SELECT ID, NAME FROM {{#%d}}"
                                                                             Integer/MAX_VALUE))
                                  :result_metadata nil}
          (check-access-rules-refusal! (count-query "VENUES"))))
      (testing "a database failure is not, whatever class of exception the driver throws"
        (mt/with-temp-vals-in-db :model/Card card-id {:result_metadata nil}
          (mt/with-dynamic-fn-redefs [qp/process-query (fn [_] (throw (ex-info "connection lost" {})))]
            (is (map? (get-in (test-util/call-tool construct/construct-notebook-query-tool
                                                   {:query (count-query "VENUES") :reasoning "count venues"})
                              [:structured-output :query])))))))))

(defn- do-with-impersonation!
  "Call `thunk` as rasta, with a connection impersonation on the test database that reads their `db_role` attribute."
  [thunk]
  (mt/with-premium-features #{:advanced-permissions}
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/ConnectionImpersonation _ {:db_id     (mt/id)
                                                       :group_id  (:id (perms/all-users-group))
                                                       :attribute "db_role"}]
        (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
        (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :query-builder-and-native)
        (mt/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:login_attributes {"db_role" "a_role"}}
          (mt/with-test-user :rasta
            (thunk)))))))

(deftest construct-tools-refuse-impersonated-model-sql-test
  (let [mp (mt/metadata-provider)]
    (mt/with-temp [:model/Card {eid     :entity_id
                                card-id :id} {:type          :model
                                              :dataset_query (lib/native-query mp "SELECT 1 AS N; SELECT 2 AS N")}]
      (do-with-impersonation!
       (fn []
         (mt/with-dynamic-fn-redefs [driver.u/supports? (let [supports? (mt/original-fn #'driver.u/supports?)]
                                                          (fn [driver feature database]
                                                            (or (= feature :connection-impersonation)
                                                                (supports? driver feature database))))]
           (doseq [tool [construct/construct-notebook-query-tool
                         slackbot-query/slackbot-construct-notebook-query-tool]]
             (let [{:keys [code text]} (test-util/tool-failure
                                        tool
                                        {:query     {:lib/type "mbql/query"
                                                     :stages   [{:lib/type    "mbql.stage/mbql"
                                                                 :source-card eid
                                                                 :aggregation [["count" {}]]}]}
                                         :reasoning "count rows"})]
               (is (= :metabase.metabot.tools.recoverable.pipeline/query-source-unavailable code))
               (is (str/includes? (str text) "SQL of a saved question or model"))
               (is (str/includes? (str text) "Do not retry"))
               (is (not (str/includes? (str text) "SELECT 1")))))
           (testing "a saved question that the agent's own SQL refers to"
             (is (=? {:error :query-source-unavailable}
                     (try (construct/check-query-runnable!
                           (lib/native-query mp (format "SELECT * FROM {{#%d}}" card-id)))
                          (catch clojure.lang.ExceptionInfo e (ex-data e))))))
           (testing "SQL that the agent wrote is still its own to fix"
             (is (=? {:error :query-preprocessing-failed}
                     (try (construct/check-query-runnable! (lib/native-query mp "SELECT 1 AS N; SELECT 2 AS N"))
                          (catch clojure.lang.ExceptionInfo e (ex-data e))))))))))))

(deftest query-for-export-withholds-impersonated-nested-question-without-its-feature-test
  (testing "a query on a saved question is withheld when its sources cannot be checked, not rendered as unchecked"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Card {inner-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                     :model/Card {outer-id :id} {:dataset_query (lib/query mp (lib.metadata/card mp inner-id))}]
        (do-with-impersonation!
         (fn []
           (let [query (lib/query mp (lib.metadata/card mp outer-id))]
             (is (some? (shared.content-store/query-for-export query false))
                 "precondition: the query is exported while the feature is available")
             (mt/with-premium-features #{}
               (is (nil? (shared.content-store/query-for-export query false)))))))))))

(deftest check-query-runnable-logs-the-reason-test
  (testing "the agent gets a general sentence, and the server log gets the reason"
    (met/with-gtaps! {:gtaps {:venues {}}}
      (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                     :model/PermissionsGroupMembership _ {:group_id group-id, :user_id (mt/user->id :rasta)}
                     :model/Sandbox                    _ {:group_id group-id, :table_id (mt/id :venues)}]
        (let [mp    (mt/metadata-provider)
              query (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
          (log.capture/with-log-messages-for-level [messages [metabase.metabot.tools.construct :info]]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"An access rule.*" (construct/check-query-runnable! query)))
            (is (some #(some->> (:e %) u/full-exception-chain
                                (some (fn [e] (str/includes? (str (ex-message e)) "more than one group table access policy"))))
                      (messages)))))))))

(deftest construct-tools-refuse-only-the-joined-table-test
  (testing "a sandbox that cannot be applied to a joined table does not stop a query on the source table alone"
    (met/with-gtaps! {:gtaps      {:products {:query      (let [mp (mt/metadata-provider)]
                                                            (lib/query mp (lib.metadata/table mp (mt/id :products))))
                                              :remappings {:cat ["variable" [:field (mt/id :products :category) nil]]}}
                                   :orders   {:query (orders-sandbox-query)}}
                      :attributes {}}
      (t2/update! :model/Database :id (mt/id) {:name "Metabot sandbox"})
      (let [joined   (assoc-in (count-query "ORDERS") [:stages 0 :breakout]
                               [["field"
                                 {:source-field ["Metabot sandbox" "PUBLIC" "ORDERS" "PRODUCT_ID"]}
                                 ["Metabot sandbox" "PUBLIC" "PRODUCTS" "CATEGORY"]]])]
        (check-access-rules-refusal! joined)
        (doseq [tool [construct/construct-notebook-query-tool
                      slackbot-query/slackbot-construct-notebook-query-tool]]
          (is (str/includes? (:text (test-util/tool-failure tool {:query joined :reasoning "orders by category"}))
                             "a query without it may still run"))
          (is (map? (get-in (test-util/call-tool tool {:query (count-query "ORDERS") :reasoning "count orders"})
                            [:structured-output :query]))))))))

(deftest construct-tools-refuse-access-rules-without-their-feature-test
  (testing "sandboxing"
    (met/with-gtaps! {:gtaps {:venues {}}}
      (t2/update! :model/Database :id (mt/id) {:name "Metabot sandbox"})
      (mt/with-premium-features #{}
        (check-access-rules-refusal! (count-query "VENUES") "Sandboxing" "paid feature"))))
  (testing "database routing"
    (mt/with-temp [:model/Database       _ {:name "destination" :router_database_id (mt/id)}
                   :model/DatabaseRouter _ {:database_id (mt/id) :user_attribute "db_name"}]
      (mt/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:login_attributes {"db_name" "destination"}}
        (mt/with-premium-features #{}
          (mt/with-test-user :rasta
            (check-access-rules-refusal! (venues-query) "Database Routing" "paid feature"))))))
  (testing "connection impersonation"
    (mt/with-premium-features #{:advanced-permissions}
      (mt/with-no-data-perms-for-all-users!
        (mt/with-temp [:model/ConnectionImpersonation _ {:db_id     (mt/id)
                                                         :group_id  (:id (perms/all-users-group))
                                                         :attribute "db_role"}]
          (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
          (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :query-builder)
          (mt/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:login_attributes {"db_role" "a_role"}}
            (mt/with-premium-features #{}
              (mt/with-test-user :rasta
                (check-access-rules-refusal! (venues-query) "Advanced Permissions" "paid feature")))
            (mt/with-premium-features #{}
              (mt/with-test-user :crowberto
                (is (map? (get-in (test-util/call-tool construct/construct-notebook-query-tool
                                                       {:query (venues-query) :reasoning "venues"})
                                  [:structured-output :query]))
                    "an admin still builds the query")))))))))

(deftest construct-tools-check-source-card-permissions-test
  (mt/with-premium-features #{:advanced-permissions}
    (let [mp     (mt/metadata-provider)
          venues (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
      (mt/with-temp [:model/Card {model-id :id} {:type :model, :dataset_query venues}
                     :model/Card {outer-eid :entity_id} {:name          "Outer model"
                                                         :type          :model
                                                         :dataset_query (lib/query mp (lib.metadata/card mp model-id))}
                     :model/Card {metric-eid :entity_id} {:type          :metric
                                                          :table_id      (mt/id :venues)
                                                          :dataset_query (lib/aggregate venues (lib/count))}]
        (mt/with-no-data-perms-for-all-users!
          (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
          (let [stage   {:lib/type "mbql.stage/mbql" :source-card outer-eid}
                queries [{:lib/type "mbql/query" :stages [stage]}
                         {:lib/type "mbql/query"
                          :stages   [(assoc stage :aggregation [["metric" {} metric-eid]])]}]
                tools   [construct/construct-notebook-query-tool
                         slackbot-query/slackbot-construct-notebook-query-tool]]
            (testing "a user who can view the data but not query its table builds a query that runs"
              (mt/with-test-user :rasta
                (doseq [query queries, tool tools]
                  (let [built (get-in (test-util/call-tool tool {:query query :reasoning "venues"})
                                      [:structured-output :query])]
                    (is (= :completed (:status (qp/process-query built))))))))
            (perms/set-table-permission! (perms/all-users-group) (mt/id :venues) :perms/view-data :blocked)
            (testing "a user who can open the model but not view the table under it gets the declared error"
              (mt/with-test-user :rasta
                (doseq [query queries, tool tools]
                  (let [{:keys [class code text]} (test-util/tool-failure tool {:query query :reasoning "venues"})]
                    (is (= :recoverable class))
                    (is (= :metabase.metabot.tools.recoverable.pipeline/query-not-permitted code))
                    (is (str/includes? text "Do not retry"))
                    (is (not (re-find #"(?i)venues" text)))))))
            (testing "an admin still builds the query"
              (mt/with-test-user :crowberto
                (doseq [query queries, tool tools]
                  (is (map? (get-in (test-util/call-tool tool {:query query :reasoning "venues"})
                                    [:structured-output :query]))))))))))))

(deftest construct-tools-load-native-sandbox-metadata-test
  (doseq [tool [construct/construct-notebook-query-tool
                slackbot-query/slackbot-construct-notebook-query-tool]]
    (met/with-gtaps! {:gtaps {:venues {:query (lib/native-query
                                               (mt/metadata-provider)
                                               "SELECT ID, NAME, CATEGORY_ID, PRICE FROM VENUES WHERE PRICE = 1")}}}
      (t2/update! :model/Database :id (mt/id) {:name "Metabot sandbox"})
      (mt/with-temp-vals-in-db :model/Card (t2/select-one-fn :card_id :model/Sandbox :table_id (mt/id :venues))
                               {:result_metadata nil}
        (let [card-id    (t2/select-one-fn :card_id :model/Sandbox :table_id (mt/id :venues))
              executions (atom 0)
              execute    qp.pipeline/*execute*
              query      (count-query "VENUES")]
          (is (nil? (t2/select-one-fn :result_metadata :model/Card :id card-id)))
          (binding [qp.pipeline/*execute* (fn [driver query respond]
                                            (swap! executions inc)
                                            (execute driver query respond))]
            (doseq [expected-executions [1 0]]
              (reset! executions 0)
              (is (map? (get-in (test-util/call-tool tool {:query query :reasoning "count venues"})
                                [:structured-output :query])))
              (is (= expected-executions @executions))
              (is (seq (t2/select-one-fn :result_metadata :model/Card :id card-id))))))))))

(deftest native-model-in-a-database-with-a-blocked-table-is-refused-test
  (testing "a native model whose result_metadata names no table is refused when any table of its database is blocked"
    (mt/with-premium-features #{:advanced-permissions}
      (let [native (lib/native-query (mt/metadata-provider) "SELECT ID, NAME FROM VENUES")
            cols   (mapv #(dissoc % :id :table_id) (mt/cols (qp/process-query native)))]
        (mt/with-temp [:model/Card {model-id :id} {:name            "Native venues model"
                                                   :type            :model
                                                   :database_id     (mt/id)
                                                   :dataset_query   native
                                                   :result_metadata cols}]
          (is (not-any? (some-fn :id :table_id) (t2/select-one-fn :result_metadata :model/Card :id model-id))
              "precondition: the stored result_metadata names no field and no table")
          (mt/with-no-data-perms-for-all-users!
            (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
            (perms/set-table-permission! (perms-group/all-users) (mt/id :categories) :perms/view-data :blocked)
            (let [query {:database (mt/id)
                         :type     :query
                         :query    {:source-table (str "card__" model-id)}}]
              (mt/with-test-user :rasta
                (testing "the query processor refuses a query on the model through the block rule"
                  (is (re-find #"You do not have permissions to run this query\."
                               (try
                                 (qp/process-query query)
                                 ""
                                 (catch clojure.lang.ExceptionInfo e
                                   (ex-message e))))))
                (testing "query-for-export refuses the query, and does not report it as unchecked"
                  (is (nil? (shared.content-store/query-for-export query true))))))))))))
