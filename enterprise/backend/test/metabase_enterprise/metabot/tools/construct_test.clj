(ns metabase-enterprise.metabot.tools.construct-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.audit-app.audit-test :as audit-test]
   [metabase-enterprise.sandbox.test-util :as sandbox.tu]
   [metabase-enterprise.test :as met]
   [metabase.api.common :as api]
   [metabase.audit-app.core :as audit]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.metadata-perms :as metabot.perms]
   [metabase.metabot.test-util :as test-util]
   [metabase.metabot.tools.construct :as construct]
   [metabase.metabot.tools.shared.content-store :as shared.content-store]
   [metabase.metabot.tools.slackbot-query :as slackbot-query]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.query-processor :as qp]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.log.capture :as log.capture]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :plugins))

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

(defn- check-sandbox-attribute-error! [attributes message]
  (met/with-gtaps! {:gtaps {:venues {:query (let [mp (mt/metadata-provider)]
                                              (lib/query mp (lib.metadata/table mp (mt/id :venues))))
                                     :remappings {:cat ["variable" [:field (mt/id :venues :category_id) nil]]}}}
                    :attributes attributes}
    (t2/update! :model/Database :id (mt/id) {:name "Metabot sandbox"})
    (let [query (count-query "VENUES")]
      (doseq [tool [construct/construct-notebook-query-tool
                    slackbot-query/slackbot-construct-notebook-query-tool]]
        (let [built (get-in (test-util/call-tool tool {:query query :reasoning "count venues"})
                            [:structured-output :query])]
          (is (map? built))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo message (qp/process-query built))))))))

(deftest construct-tools-allow-missing-sandbox-attribute-test
  (check-sandbox-attribute-error! {"something_random" 50} #"Query requires user attribute `cat`"))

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

(deftest construct-tools-allow-invalid-sandbox-attribute-test
  (check-sandbox-attribute-error! {"cat" "a"} #"User attribute `cat` value `a` cannot be coerced"))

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

(deftest source-card-on-a-sandboxed-table-builds-test
  (testing "a sandboxed user builds a query on a model over the sandboxed table, with only the sandbox's columns"
    (met/with-gtaps! {:gtaps {:venues {:query (sandbox.tu/restricted-column-query (mt/id))}}}
      (mt/with-temp [:model/Card {model-eid :entity_id} {:name          "Venues model"
                                                         :type          :model
                                                         :database_id   (mt/id)
                                                         :table_id      (mt/id :venues)
                                                         :dataset_query {:database (mt/id)
                                                                         :type     :query
                                                                         :query    {:source-table (mt/id :venues)}}}]
        (is (not (contains? (get (metabot.perms/sandbox-restricted-fields #{(mt/id :venues)}) (mt/id :venues))
                            (mt/id :venues :price)))
            "precondition: the sandbox hides PRICE")
        (let [calls (atom 0)
              built (mt/with-dynamic-fn-redefs [shared.content-store/card-sources-accessible?
                                                (fn [& args]
                                                  (swap! calls inc)
                                                  (apply (mt/original-fn
                                                          #'shared.content-store/card-sources-accessible?)
                                                         args))]
                      (construct/execute-representations-query
                       {:lib/type "mbql/query"
                        :stages   [{:lib/type "mbql.stage/mbql" :source-card model-eid}]}))
              names (into #{} (map :name) (get-in built [:structured-output :result-columns]))]
          (is (= 1 @calls) "the card source check ran, and cleared the model")
          (is (contains? names "NAME"))
          (doseq [hidden ["PRICE" "LATITUDE" "LONGITUDE"]]
            (is (not (contains? names hidden)) hidden)))))))

(deftest native-model-in-a-database-with-a-blocked-table-is-refused-test
  (testing "a native model whose result_metadata names no table is refused when any table of its database is blocked"
    (mt/with-premium-features #{:advanced-permissions}
      (let [native (lib/native-query (mt/metadata-provider) "SELECT ID, NAME FROM VENUES")
            cols   (mapv #(dissoc % :id :table_id) (mt/cols (qp/process-query native)))]
        (mt/with-temp [:model/Card {model-id :id model-eid :entity_id} {:name            "Native venues model"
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
                  (is (nil? (shared.content-store/query-for-export query true))))
                (testing "the build of a query on the model is refused"
                  (is (=? {:agent-error? true :error :card-source-not-runnable :status-code 403}
                          (try
                            (construct/execute-representations-query
                             {:lib/type "mbql/query"
                              :stages   [{:lib/type "mbql.stage/mbql" :source-card model-eid}]})
                            nil
                            (catch clojure.lang.ExceptionInfo e
                              (ex-data e))))))))))))))

(defn- card-source-error-data
  "Build a query on the Card with `card-eid`, and return the `ex-data` of the error that refuses it, or nil."
  [card-eid]
  (try
    (construct/execute-representations-query
     {:lib/type "mbql/query"
      :stages   [{:lib/type "mbql.stage/mbql" :source-card card-eid}]})
    nil
    (catch clojure.lang.ExceptionInfo e
      (ex-data e))))

(defn- audit-card-refusal
  "Run a query on the audit-DB Card with `card-id`, and return the message of the exception that refuses it, or nil."
  [card-id]
  (try
    (qp/process-query {:database audit/audit-db-id
                       :type     :query
                       :query    {:source-table (str "card__" card-id)}})
    nil
    (catch clojure.lang.ExceptionInfo e
      (ex-message e))))

(deftest source-card-the-audit-check-refuses-is-refused-test
  (testing "a non-admin gets a final, declared error for a card that the audit check refuses outside preprocessing"
    (audit-test/with-audit-db-restoration!
      (mt/with-temp [:model/PermissionsGroup           {group-id :id}                    {}
                     :model/PermissionsGroupMembership _                                 {:group_id group-id
                                                                                          :user_id  (mt/user->id :rasta)}
                     :model/Table                      {table-id :id}                    {:db_id audit/audit-db-id
                                                                                          :name  "NOT_A_VIEW"}
                     :model/Field                      _                                 {:table_id  table-id
                                                                                          :name      "ID"
                                                                                          :base_type :type/Integer}
                     :model/Card                       {card-id :id card-eid :entity_id} {:name          "Not a view"
                                                                                          :type          :model
                                                                                          :database_id   audit/audit-db-id
                                                                                          :table_id      table-id
                                                                                          :dataset_query {:database audit/audit-db-id
                                                                                                          :type     :query
                                                                                                          :query    {:source-table table-id}}}]
        ;; the EE check refuses a user who cannot read the analytics collection before it looks at the tables
        (perms/grant-collection-read-permissions! group-id (audit/default-audit-collection))
        (mt/with-test-user :rasta
          (testing "with the audit-app feature, the EE check refuses a table that is not an audit view"
            (mt/with-premium-features #{:audit-app}
              (is (= "Audit queries are only allowed on audit views" (audit-card-refusal card-id))
                  "precondition: the query processor refuses a query on the card")
              (is (=? {:agent-error? true :error :card-source-preprocessing-failed :status-code 400}
                      (card-source-error-data card-eid)))))
          (testing "without the audit-app feature, the OSS check refuses every query on the audit DB"
            (mt/with-premium-features #{}
              (is (= "Querying this database requires the audit-app feature flag" (audit-card-refusal card-id))
                  "precondition: the query processor refuses a query on the card")
              (is (=? {:agent-error? true :error :card-source-preprocessing-failed :status-code 400}
                      (card-source-error-data card-eid))))))))))
