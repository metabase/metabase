(ns metabase-enterprise.data-testing.security-repros-test
  "Data tests refuse impersonated users, and send the warehouse input SQL as written, and the query under test and
  expectation SQL as written apart from their table references.

  No test opens a warehouse connection. Each runs against a Database row with the `:postgres` engine whose details
  point at a closed port, and replaces three driver methods with a recorder: `driver/do-with-test-connection` calls its
  body with a `java.sql.Connection` that implements no method, and `driver/execute-on-connection!` and
  `driver/query-on-connection` record the SQL they are given and return a stand-in result. The QP control replaces
  `driver/execute-reducible-query` the same way. A failure shows the recorded SQL."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.impersonation.driver :as impersonation.driver]
   [metabase-enterprise.impersonation.util-test :as impersonation.util-test]
   [metabase.actions.models :as actions.models]
   [metabase.driver :as driver]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.query-processor :as qp]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private card-sql
  "The SQL of the card under test."
  "SELECT id FROM public.orders")

(def ^:private orders
  "The table the card reads, as an input names it."
  {:schema "public" :name "orders"})

(def ^:private sql-input
  "An input standing in for `public.orders`."
  {:table orders :format "sql" :sql "SELECT 1 AS id"})

(def ^:private output-expectation
  "An `empty` expectation of a card or segment test, which reads the output as `{{output}}`."
  {:type "empty" :name "check" :sql "SELECT * FROM {{output}} WHERE 1 = 0"})

(defn- do-with-unreachable-postgres
  "Calls `f` with the id of a `:postgres` Database whose details point at a closed port, holding the table
  `public.orders` with the integer column `id` in its metadata."
  [f]
  (mt/with-temp [:model/Database {db-id :id} {:engine  :postgres
                                              :details {:host "127.0.0.1" :port 1 :dbname "unreachable" :user "nobody"}}
                 :model/Table    {table-id :id} {:db_id db-id :schema "public" :name "orders" :active true}
                 :model/Field    _ {:table_id table-id :name "id" :base_type :type/Integer :database_type "int4"}]
    (f db-id)))

(def ^:private no-op-connection
  "A connection that implements no method, so any use of it throws."
  (reify java.sql.Connection))

(defn- with-recorder!
  "Calls `thunk` with the warehouse replaced by a recorder. Returns `{:result :sent :params :roles}`: what `thunk`
  returned or `{:thrown message}`, each statement handed to the warehouse in order, the parameters bound to each, and
  the impersonation role of the current user at each connection checkout, as `set-role-if-supported!` computes it
  outside a query."
  [thunk]
  (let [sent   (atom [])
        params (atom [])
        roles  (atom [])
        record (fn [sql statement-params]
                 (swap! sent conj sql)
                 (swap! params conj (vec statement-params)))]
    ;; `with-redefs`: these are multimethods, and the API run happens on a server thread.
    (with-redefs [driver/do-with-test-connection (fn [_driver database f]
                                                   (swap! roles conj (impersonation.driver/connection-impersonation-role
                                                                      database))
                                                   (f no-op-connection))
                  driver/execute-on-connection!  (fn [_driver _conn [sql statement-params]]
                                                   (record sql statement-params)
                                                   {:rows-affected 0})
                  driver/query-on-connection     (fn [_driver _conn [sql statement-params] _opts]
                                                   (record sql statement-params)
                                                   {:columns [{:name "id" :database_type "int4"}] :rows []})]
      {:result (try (thunk) (catch Exception e {:thrown (ex-message e)}))
       :sent   @sent
       :params @params
       :roles  @roles})))

(defn- run-card-test!
  "Saves a native card of `sql`, [[card-sql]] by default, on the Database `db-id` and a test of it with one SQL input
  standing in for `public.orders` and one `empty` expectation, and runs the test as crowberto."
  ([db-id input-sql expectation-sql]
   (run-card-test! db-id card-sql input-sql expectation-sql))
  ([db-id sql input-sql expectation-sql]
   (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (lib/native-query
                                                                 (lib-be/application-database-metadata-provider db-id)
                                                                 sql)}
                  :model/CardTest {test-id :id} {:card_id      card-id
                                                 :inputs       [{:table orders :format :sql :sql input-sql}]
                                                 :expectations [{:type :empty :name "check" :sql expectation-sql}]}]
     (data-testing.test-util/run-as-admin! :card
                                           (t2/select-one :model/Card :id card-id)
                                           (t2/select-one :model/CardTest :id test-id)))))

(def ^:private escape-sql
  "Native SQL that leaves the impersonated role, then reads."
  "RESET ROLE; SELECT 1 AS id")

(defn- process-native-query!
  "Runs native `sql` on the Database `db-id` through the query processor, with the warehouse replaced by a recorder.
  Returns `{:result :sent}`: the result or `{:thrown message}`, and the native SQL of each query handed to the
  warehouse."
  [db-id sql]
  (let [sent (atom [])]
    (with-redefs [driver/execute-reducible-query (fn [_driver query _context respond]
                                                   (swap! sent conj (get-in query [:qp/compiled :query]))
                                                   (respond {:cols [{:name "id"}]} [[1]]))]
      {:result (try (qp/process-query (lib/native-query (lib-be/application-database-metadata-provider db-id) sql))
                    (catch Exception e {:thrown (ex-message e)}))
       :sent   @sent})))

(defn- card-test-body
  "The body that creates a test of the card `card-id` with `input-sql` standing in for `public.orders` and one `empty`
  expectation of `expectation-sql`."
  [card-id input-sql expectation-sql]
  {:card_id      card-id
   :name         "impersonated"
   :inputs       [{:table orders :format "sql" :sql input-sql}]
   :expectations [{:type "empty" :name "check" :sql expectation-sql}]})

(defn- create-and-run-as!
  "Creates, through the API as `user`, a test of the card `card-id` from [[card-test-body]], and runs it through the API
  as `user`. Returns the run's response, or the creation's response when creation fails."
  [user card-id input-sql expectation-sql]
  (let [created (mt/user-http-request user :post "ee/card-test" (card-test-body card-id input-sql expectation-sql))]
    (if-let [test-id (:id created)]
      (mt/user-http-request user :post (str "ee/card-test/" test-id "/run"))
      created)))

(deftest impersonated-user-cannot-save-or-run-a-data-test-test
  (mt/with-premium-features #{:advanced-permissions :transforms-testing :transforms-basic}
    (do-with-unreachable-postgres
     (fn [db-id]
       (mt/with-db (t2/select-one :model/Database :id db-id)
         ;; Real policy rows: rasta's group is impersonated on the Database with the role `limited_role`, and has
         ;; unrestricted view-data and native query permission on it. The All Users group has no data permission on it.
         (impersonation.util-test/with-impersonations! {:impersonations [{:db-id db-id :attribute "role_attr"}]
                                                        :attributes     {"role_attr" "limited_role"}}
           (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (lib/native-query
                                                                         (lib-be/application-database-metadata-provider db-id)
                                                                         card-sql)}
                          :model/CardTest {test-id :id} {:card_id      card-id
                                                         :inputs       [sql-input]
                                                         :expectations [output-expectation]}]
             (testing "control: the query processor sends rasta's single SELECT"
               (is (= ["SELECT 1 AS id"] (:sent (process-native-query! db-id "SELECT 1 AS id")))))
             (testing "control: the query processor refuses rasta's native query that resets the role, and sends nothing"
               (let [{:keys [result sent]} (process-native-query! db-id escape-sql)]
                 (is (re-find #"Must be a single select statement" (str (:thrown result))))
                 (is (= [] sent))))
             (testing "rasta cannot save a data test of single SELECTs, and nothing reaches the warehouse"
               (let [{:keys [result sent roles]}
                     (with-recorder! #(mt/user-http-request :rasta :post 403 "ee/card-test"
                                                            (card-test-body card-id "SELECT 1 AS id"
                                                                            "SELECT * FROM {{output}} WHERE 1 = 0")))]
                 (is (= "card-test.impersonated-user" (:error-code result)) (pr-str result))
                 (is (= [] sent))
                 (is (= [] roles))))
             (testing "rasta cannot save a data test whose SQL resets the role, and nothing reaches the warehouse"
               (let [{:keys [result sent]}
                     (with-recorder! #(mt/user-http-request :rasta :post 403 "ee/card-test"
                                                            (card-test-body card-id (str "SELECT 1 AS id; " escape-sql)
                                                                            "RESET ROLE; SELECT * FROM {{output}} WHERE 1 = 0")))]
                 (is (= "card-test.impersonated-user" (:error-code result)) (pr-str result))
                 (is (= [] sent))))
             (testing "rasta cannot run a data test that an admin saved, and nothing reaches the warehouse"
               (let [{:keys [result sent roles]}
                     (with-recorder! #(mt/user-http-request :rasta :post 403 (str "ee/card-test/" test-id "/run")))]
                 (is (= "card-test.impersonated-user" (:error-code result)) (pr-str result))
                 (is (= [] sent))
                 (is (= [] roles))))
             (testing "a user who is not impersonated on the Database saves and runs a data test"
               (mt/with-group-for-user [group :lucky]
                 (mt/with-db-perms-for-group! group db-id {:perms/view-data      :unrestricted
                                                           :perms/create-queries :query-builder-and-native}
                   (let [{:keys [result sent roles]}
                         (with-recorder! #(create-and-run-as! :lucky card-id "SELECT 1 AS id"
                                                              "SELECT * FROM {{output}} WHERE 1 = 0"))]
                     (is (= "passed" (:status result)) (pr-str result))
                     (is (= [nil] roles))
                     (is (seq sent))))))
             (testing "an admin saves and runs a data test"
               (let [{:keys [result sent roles]}
                     (with-recorder! #(create-and-run-as! :crowberto card-id "SELECT 1 AS id"
                                                          "SELECT * FROM {{output}} WHERE 1 = 0"))]
                 (is (= "passed" (:status result)) (pr-str result))
                 (is (= [nil] roles))
                 (is (seq sent))))
             (testing "an admin runs the data test that rasta is refused"
               (let [{:keys [result]}
                     (with-recorder! #(mt/user-http-request :crowberto :post 200 (str "ee/card-test/" test-id "/run")))]
                 (is (= "passed" (:status result)) (pr-str result)))))))))))

(def ^:private string-with-a-call-sql
  "An `empty` expectation that Postgres reads as a string concatenation: `E'\\\\'` is one backslash, and the
  dollar-quoted text after it a string, so `set_config` is text and never runs. SQLGlot's rebuild writes the first
  string as `e'\\'`, which ends one quote later, so in a rebuild the call would run."
  (str "SELECT E'\\\\' || $q$' || set_config($z$role$z$, $z$postgres$z$, false) --$q$ AS id"
       " FROM {{output}} WHERE 1 = 0"))

(deftest data-test-sends-sql-as-written-test
  (mt/with-premium-features #{:transforms-testing :transforms-basic}
    (do-with-unreachable-postgres
     (fn [db-id]
       (testing "the run sends input SQL as written"
         (let [{:keys [result sent]} (with-recorder! #(run-card-test! db-id "select 1 AS id -- one"
                                                                      "SELECT * FROM {{output}} WHERE 1 = 0"))]
           (is (= :passed (:status result)) (pr-str result))
           (is (some #(re-find #"^CREATE TEMPORARY TABLE \S+ AS select 1 AS id -- one$" %) sent) (pr-str sent))))
       (testing "`empty` expectation SQL is sent as written apart from its table, so its E'' string ends where its author ended it"
         (let [{:keys [result sent]} (with-recorder! #(run-card-test! db-id "SELECT 1 AS id" string-with-a-call-sql))]
           (is (= :passed (:status result)) (pr-str result))
           (is (some #(str/includes? % (str/replace string-with-a-call-sql #" FROM .*$" " FROM ")) sent) (pr-str sent))
           (is (some #(re-find #" FROM \S+ AS __mb_output WHERE 1 = 0" %) sent) (pr-str sent))))
       (testing "the card's own SQL is sent as written apart from its table"
         (let [{:keys [result sent]} (with-recorder! #(run-card-test! db-id "select  id -- the id\nFROM public.orders"
                                                                      "SELECT 1 AS id" "SELECT * FROM {{output}} WHERE 1 = 0"))]
           (is (= :passed (:status result)) (pr-str result))
           (is (some #(re-find #"^CREATE TEMPORARY TABLE \S+ AS select  id -- the id\nFROM \S+ AS orders$" %) sent)
               (pr-str sent))))))))

(def ^:private transform-expectation
  "An `empty` expectation of a transform test, which reads the transform's target, `public.orders_summary`."
  {:type "empty" :name "check" :sql "SELECT * FROM public.orders_summary WHERE 1 = 0"})

(deftest impersonated-user-cannot-save-or-run-a-test-of-any-subject-test
  (data-testing.test-util/with-transforms-enabled #{:advanced-permissions :transforms-testing :transforms-basic}
    (do-with-unreachable-postgres
     (fn [db-id]
       (let [mp       (lib-be/application-database-metadata-provider db-id)
             table-id (t2/select-one-pk :model/Table :db_id db-id)
             field-id (t2/select-one-pk :model/Field :table_id table-id)]
         (mt/with-temp [:model/Card          {card-id :id}           {:dataset_query (lib/native-query mp card-sql)}
                        :model/CardTest      {card-test-id :id}      {:card_id      card-id
                                                                      :inputs       [sql-input]
                                                                      :expectations [output-expectation]}
                        :model/Transform     {transform-id :id}      {:name   "orders summary"
                                                                      :source {:type :query :query (lib/native-query mp card-sql)}
                                                                      :target {:type "table" :schema "public" :name "orders_summary"
                                                                               :database db-id}}
                        :model/TransformTest {transform-test-id :id} {:transform_id transform-id
                                                                      :inputs       [sql-input]
                                                                      :expectations [transform-expectation]}
                        :model/Segment       {segment-id :id}        {:name       "positive ids"
                                                                      :table_id   table-id
                                                                      :definition (lib/filter (lib/query mp (lib.metadata/table mp table-id))
                                                                                              (lib/> (lib.metadata/field mp field-id) 0))}
                        :model/SegmentTest   {segment-test-id :id}   {:segment_id   segment-id
                                                                      :inputs       [sql-input]
                                                                      :expectations [output-expectation]}]
           (mt/with-db (t2/select-one :model/Database :id db-id)
             ;; As in `impersonated-user-cannot-save-or-run-a-data-test-test`, rasta's group is impersonated on the
             ;; Database, with unrestricted view-data and native query permission; here it may also write transforms.
             (impersonation.util-test/with-impersonations! {:impersonations [{:db-id db-id :attribute "role_attr"}]
                                                            :attributes     {"role_attr" "limited_role"}}
               (perms/set-database-permission! &group db-id :perms/transforms :yes)
               (mt/with-data-analyst-role! (mt/user->id :rasta)
                 (let [created  (atom [])
                       requests [["transform-test" :model/TransformTest
                                  [[:post "ee/transform-test" {:transform_id transform-id :name "t" :inputs [sql-input]
                                                               :expectations [transform-expectation]}]
                                   [:put (str "ee/transform-test/" transform-test-id)
                                    {:expectations [(assoc transform-expectation :name "changed")]}]
                                   [:post (str "ee/transform-test/" transform-test-id "/run")]]]
                                 ["segment-test" :model/SegmentTest
                                  [[:post "ee/segment-test" {:segment_id segment-id :name "t" :inputs [sql-input]
                                                             :expectations [output-expectation]}]
                                   [:put (str "ee/segment-test/" segment-test-id)
                                    {:expectations [(assoc output-expectation :name "changed")]}]
                                   [:post (str "ee/segment-test/" segment-test-id "/run")]]]
                                 ["card-test" :model/CardTest
                                  [[:put (str "ee/card-test/" card-test-id)
                                    {:expectations [(assoc output-expectation :name "changed")]}]]]]
                       ;; Sends the request with the warehouse replaced by a recorder, and keeps the id of a test it
                       ;; creates, to delete it after.
                       request! (fn [model user method path body]
                                  (let [recorded (with-recorder! #(apply mt/user-http-request user method path
                                                                         (when body [body])))]
                                    (when-let [id (and (= :post method) (not (str/ends-with? path "/run"))
                                                       (:id (:result recorded)))]
                                      (swap! created conj [model id]))
                                    recorded))]
                   (try
                     (doseq [[prefix model prefix-requests] requests
                             [method path body]             prefix-requests]
                       (testing (str (u/upper-case-en (name method)) " " path)
                         (testing "rasta is refused, and nothing reaches the warehouse"
                           (let [{:keys [result sent roles]} (request! model :rasta method path body)]
                             (is (= (str prefix ".impersonated-user") (:error-code result)) (pr-str result))
                             (is (= [] sent))
                             (is (= [] roles))))
                         (testing "control: an admin's same request succeeds"
                           (let [{:keys [result sent]} (request! model :crowberto method path body)]
                             (if (str/ends-with? path "/run")
                               (do (is (= "passed" (:status result)) (pr-str result))
                                   (is (seq sent)))
                               (is (pos-int? (:id result)) (pr-str result)))))))
                     (finally
                       (doseq [[model id] @created]
                         (t2/delete! model :id id))
                       (t2/delete! :model/DataTestRun :test_id [:in [card-test-id transform-test-id segment-test-id]])))))))))))))

(deftest impersonated-user-cannot-run-a-data-test-in-a-suite-or-revert-one-test
  (mt/with-premium-features #{:advanced-permissions :transforms-testing :transforms-basic}
    (do-with-unreachable-postgres
     (fn [db-id]
       (mt/with-db (t2/select-one :model/Database :id db-id)
         ;; As in `impersonated-user-cannot-save-or-run-a-data-test-test`, rasta's group is impersonated on the
         ;; Database, with unrestricted view-data and native query permission.
         (impersonation.util-test/with-impersonations! {:impersonations [{:db-id db-id :attribute "role_attr"}]
                                                        :attributes     {"role_attr" "limited_role"}}
           (mt/with-temp [:model/Card      {card-id :id}  {:dataset_query (lib/native-query
                                                                           (lib-be/application-database-metadata-provider db-id)
                                                                           card-sql)}
                          :model/TestSuite {suite-id :id} {}]
             ;; Created and edited through the API, which records the revisions a revert needs.
             (let [{test-id :id eid :entity_id} (mt/user-http-request :crowberto :post 200 "ee/card-test"
                                                                      (card-test-body card-id "SELECT 1 AS id"
                                                                                      "SELECT * FROM {{output}} WHERE 1 = 0"))
                   path        (str "ee/card-test/" test-id)
                   revert      {:entity "card-test" :id test-id :revision_id nil}
                   creation-id (->> (mt/user-http-request :crowberto :get 200 (str "revision/card-test/" test-id))
                                    (some #(when (:is_creation %) (:id %))))]
               (try
                 (is (pos-int? creation-id) "premise: the test has a creation revision")
                 (mt/user-http-request :crowberto :put 200 path {:expectations [(assoc output-expectation :name "changed")]})
                 (data-testing.test-util/add-members! suite-id [[:card eid]])
                 (mt/with-data-analyst-role! (mt/user->id :rasta)
                   (testing "a suite run by rasta finds the member forbidden, with no error, and nothing reaches the warehouse"
                     (let [{:keys [result sent roles]}
                           (with-recorder! #(mt/user-http-request :rasta :post 200 (str "ee/test-suite/" suite-id "/run")))]
                       (is (= ["forbidden"] (map :status (:members result))) (pr-str result))
                       (is (= "failed" (:status result)))
                       (is (not-any? :error (:members result)) (pr-str result))
                       (is (= [] sent))
                       (is (= [] roles))
                       (is (zero? (t2/count :model/DataTestRun :test_type "card" :test_id test-id)))))
                   (testing "rasta cannot revert the test to other expectations, and the test keeps its expectations"
                     (let [{:keys [result sent]}
                           (with-recorder! #(mt/user-http-request :rasta :post 403 "revision/revert"
                                                                  (assoc revert :revision_id creation-id)))]
                       (is (= "card-test.impersonated-user" (:error-code result)) (pr-str result))
                       (is (= [] sent))
                       (is (= ["changed"] (map :name (t2/select-one-fn :expectations :model/CardTest :id test-id)))))))
                 (testing "control: an admin's run of the same suite passes"
                   (let [{:keys [result sent]}
                         (with-recorder! #(mt/user-http-request :crowberto :post 200 (str "ee/test-suite/" suite-id "/run")))]
                     (is (=? {:status "passed" :members [{:status "passed"}]} result) (pr-str result))
                     (is (seq sent))))
                 (testing "control: an admin's same revert succeeds"
                   (mt/user-http-request :crowberto :post 200 "revision/revert" (assoc revert :revision_id creation-id))
                   (is (= ["check"] (map :name (t2/select-one-fn :expectations :model/CardTest :id test-id)))))
                 (finally
                   (t2/delete! :model/DataTestRun :test_type "card" :test_id test-id)
                   (t2/delete! :model/CardTest :id test-id)))))))))))

(deftest impersonated-user-cannot-save-or-run-an-action-test-test
  (mt/with-premium-features #{:advanced-permissions :transforms-testing}
    (do-with-unreachable-postgres
     (fn [db-id]
       (t2/update! :model/Database :id db-id
                   {:settings (assoc (t2/select-one-fn :settings :model/Database :id db-id) :database-enable-actions true)})
       (mt/with-db (t2/select-one :model/Database :id db-id)
         (mt/with-temp [:model/Card      {model-id :id} {:type          :model
                                                         :dataset_query (lib/native-query
                                                                         (lib-be/application-database-metadata-provider db-id)
                                                                         card-sql)}
                        :model/TestSuite {suite-id :id} {}
                        :model/Database  {other-db-id :id} {}]
           (let [action-id (:id (first (actions.models/create-actions!
                                        [{:type          :query
                                          :name          "Bump the ids"
                                          :model_id      model-id
                                          :database_id   db-id
                                          :creator_id    (mt/user->id :crowberto)
                                          :parameters    []
                                          :dataset_query (lib/native-query
                                                          (lib-be/application-database-metadata-provider db-id)
                                                          "UPDATE public.orders SET id = id + 1 WHERE id > 0")}])))
                 body      {:action_id    action-id
                            :name         "impersonated"
                            :inputs       [{:table orders :format "sql" :sql "SELECT 1 AS id"}]
                            :expectations [{:type "empty" :name "check" :sql "SELECT * FROM public.orders WHERE id < 0"}]}
                 created   (atom [])
                 ;; Sends the request with the warehouse replaced by a recorder, and keeps the id of a test it creates.
                 request!  (fn [user method path & [request-body]]
                             (let [recorded (with-recorder! #(apply mt/user-http-request user method path
                                                                    (when request-body [request-body])))]
                               (when-let [id (and (= "ee/action-test" path) (:id (:result recorded)))]
                                 (swap! created conj id))
                               recorded))]
             (try
               (let [{test-id :id eid :entity_id} (:result (request! :crowberto :post "ee/action-test" body))
                     path                         (str "ee/action-test/" test-id)
                     run-path                     (str path "/run")
                     suite-path                   (str "ee/test-suite/" suite-id "/run")
                     may-run?                     (fn [user]
                                                    (mt/with-current-user (mt/user->id user)
                                                      (mi/can-query? (t2/hydrate (t2/select-one :model/ActionTest :id test-id)
                                                                                 :can_query))))
                     members                      (fn [suite-run] (mapv #(select-keys % [:status :error]) (:members suite-run)))]
                 (is (pos-int? test-id) "premise: an admin saves the action test")
                 (data-testing.test-util/add-members! suite-id [[:action eid]])
                 (testing "control: rasta, impersonated on another Database, may run the test, alone and in a suite"
                   (impersonation.util-test/with-impersonations! {:impersonations [{:db-id other-db-id :attribute "role_attr"}]
                                                                  :attributes     {"role_attr" "limited_role"}}
                     (mt/with-data-analyst-role! (mt/user->id :rasta)
                       (is (true? (may-run? :rasta)))
                       (let [{:keys [result sent]} (request! :rasta :post run-path)]
                         (is (= "passed" (:status result)) (pr-str result))
                         (is (seq sent)))
                       (let [{:keys [result sent]} (request! :rasta :post suite-path)]
                         (is (= [{:status "passed"}] (members result)) (pr-str result))
                         (is (seq sent))))))
                 ;; As in `impersonated-user-cannot-save-or-run-a-data-test-test`, rasta's group is impersonated on the
                 ;; Database, with unrestricted view-data and native query permission.
                 (impersonation.util-test/with-impersonations! {:impersonations [{:db-id db-id :attribute "role_attr"}]
                                                                :attributes     {"role_attr" "limited_role"}}
                   (mt/with-data-analyst-role! (mt/user->id :rasta)
                     (testing "premise: rasta reads the action test"
                       (is (= test-id (:id (mt/user-http-request :rasta :get 200 path)))))
                     (testing "rasta may not run the action test"
                       (is (false? (may-run? :rasta))))
                     (let [runs-before (t2/count :model/DataTestRun :test_type "action" :test_id test-id)]
                       (testing "a run by rasta is refused with the typed 403, and nothing reaches the warehouse"
                         (let [{:keys [result sent roles]}
                               (with-recorder! #(mt/user-http-request :rasta :post 403 run-path))]
                           (is (= "action-test.impersonated-user" (:error-code result)) (pr-str result))
                           (is (= [] sent))
                           (is (= [] roles))))
                       (testing "a run of a test rasta may not read is refused without the typed code"
                         (let [{:keys [result sent]}
                               (with-recorder! #(mt/with-non-admin-groups-no-root-collection-perms
                                                  (mt/user-http-request :rasta :post 403 run-path)))]
                           (is (= "You don't have permissions to do that." result) (pr-str result))
                           (is (= [] sent))))
                       (testing "a suite run by rasta finds the member forbidden, with no error, and nothing reaches the warehouse"
                         (let [{:keys [result sent roles]} (request! :rasta :post suite-path)]
                           (is (= [{:status "forbidden"}] (members result)) (pr-str result))
                           (is (= [] sent))
                           (is (= [] roles))))
                       (is (= runs-before (t2/count :model/DataTestRun :test_type "action" :test_id test-id))
                           "no run is recorded"))
                     ;; Only a superuser may edit an action, and saving a test of an action needs that, so the
                     ;; permission check refuses rasta before the impersonation check is reached.
                     (testing "rasta saves no action test: 403, and nothing reaches the warehouse"
                       (doseq [[method request-path request-body] [[:post "ee/action-test" body]
                                                                   [:put path {:expectations [(assoc (first (:expectations body))
                                                                                                     :name "changed")]}]]]
                         (let [{:keys [result sent]} (with-recorder! #(mt/user-http-request :rasta method 403 request-path
                                                                                            request-body))]
                           (is (= "You don't have permissions to do that." result) (pr-str result))
                           (is (= [] sent))))
                       (is (= ["check"] (map :name (t2/select-one-fn :expectations :model/ActionTest :id test-id)))))))
                 (testing "control: an admin may run the same test, and its SQL reaches the warehouse"
                   (is (true? (may-run? :crowberto)))
                   (let [{:keys [result sent]} (request! :crowberto :post run-path)]
                     (is (= "passed" (:status result)) (pr-str result))
                     (is (some #(str/starts-with? % "UPDATE ") sent) (pr-str sent))))
                 (testing "control: an admin's run of the same suite passes"
                   (let [{:keys [result sent]} (request! :crowberto :post suite-path)]
                     (is (=? {:status "passed" :members [{:status "passed"}]} result) (pr-str result))
                     (is (seq sent)))))
               (finally
                 (t2/delete! :model/DataTestRun :test_type "action" :test_id [:in (conj @created 0)])
                 (actions.models/delete-actions! [action-id]))))))))))

(defn- seen-by!
  "What `user` gets, with the warehouse replaced by a recorder: whether they may run each of `tests`, `[model id]`
  pairs, as their `:can_query` answers; the HTTP status and body of each of `run-paths`, and whether the run sent
  anything; the status and error of each member of a run of the suite `suite-id`, and whether it sent anything; and the
  error of each member of the suite's history entry for the run `history-run-id`."
  [user tests run-paths suite-id history-run-id]
  (let [sent?   (comp boolean seq :sent)
        suite   (with-recorder! #(mt/user-http-request user :post 200 (str "ee/test-suite/" suite-id "/run")))
        history (->> (mt/user-http-request user :get 200 (str "ee/test-suite/" suite-id "/runs"))
                     :data
                     (some #(when (= history-run-id (:id %)) %)))]
    {:may-run (mt/with-current-user (mt/user->id user)
                (mapv (fn [[model id]] (mi/can-query? (t2/hydrate (t2/select-one model :id id) :can_query))) tests))
     :runs    (mapv (fn [path]
                      (let [recorded (with-recorder! #(mt/user-http-request-full-response user :post path))]
                        {:status (get-in recorded [:result :status])
                         :body   (let [body (get-in recorded [:result :body])]
                                   (if (string? body) body (select-keys body [:status :error-code])))
                         :sent?  (sent? recorded)}))
                    run-paths)
     :suite   {:members (mapv #(select-keys % [:status :error]) (:members (:result suite)))
               :sent?   (sent? suite)}
     :history (mapv :error (:members history))}))

(deftest impersonated-user-may-not-run-a-data-test-test
  (data-testing.test-util/with-transforms-enabled #{:advanced-permissions :transforms-testing :transforms-basic}
    (do-with-unreachable-postgres
     (fn [db-id]
       (do-with-unreachable-postgres
        (fn [other-db-id]
          (let [mp       (lib-be/application-database-metadata-provider db-id)
                table-id (t2/select-one-pk :model/Table :db_id db-id)
                field-id (t2/select-one-pk :model/Field :table_id table-id)]
            (mt/with-temp [:model/Card          {card-id :id}           {:dataset_query (lib/native-query mp card-sql)}
                           :model/CardTest      {card-test-id :id
                                                 card-test-eid :entity_id} {:card_id      card-id
                                                                            :inputs       [sql-input]
                                                                            :expectations [output-expectation]}
                           ;; A test with no input for the table its card reads: every run of it is refused with a
                           ;; message, which the suite's history keeps.
                           :model/CardTest      {refused-id :id
                                                 refused-eid :entity_id}   {:card_id      card-id
                                                                            :inputs       []
                                                                            :expectations [output-expectation]}
                           :model/Segment       {segment-id :id}        {:name       "positive ids"
                                                                         :table_id   table-id
                                                                         :definition (lib/filter (lib/query mp (lib.metadata/table mp table-id))
                                                                                                 (lib/> (lib.metadata/field mp field-id) 0))}
                           :model/SegmentTest   {segment-test-id :id
                                                 segment-test-eid :entity_id} {:segment_id   segment-id
                                                                               :inputs       [sql-input]
                                                                               :expectations [output-expectation]}
                           :model/Transform     {transform-id :id}      {:name   "orders summary"
                                                                         :source {:type :query :query (lib/native-query mp card-sql)}
                                                                         :target {:type "table" :schema "public" :name "orders_summary"
                                                                                  :database db-id}}
                           :model/TransformTest {transform-test-id :id
                                                 transform-test-eid :entity_id} {:transform_id transform-id
                                                                                 :inputs       [sql-input]
                                                                                 :expectations [transform-expectation]}
                           :model/TestSuite     {suite-id :id}          {}]
              (data-testing.test-util/add-members! suite-id [[:card card-test-eid] [:segment segment-test-eid]
                                                             [:transform transform-test-eid] [:card refused-eid]])
              (mt/with-db (t2/select-one :model/Database :id db-id)
                (let [tests       [[:model/CardTest card-test-id] [:model/SegmentTest segment-test-id]
                                   [:model/TransformTest transform-test-id]]
                      run-paths   [(str "ee/card-test/" card-test-id "/run") (str "ee/segment-test/" segment-test-id "/run")
                                   (str "ee/transform-test/" transform-test-id "/run")]
                      ;; The history entry each reader reads: an admin's run, in which the last member is refused with
                      ;; a message.
                      history-run (:id (:result (with-recorder! #(mt/user-http-request :crowberto :post 200
                                                                                       (str "ee/test-suite/" suite-id "/run")))))
                      observe!    #(seen-by! % tests run-paths suite-id history-run)
                      may-run     {:may-run [true true true]
                                   :runs    (repeat 3 {:status 200 :body {:status "passed"} :sent? true})
                                   :suite   {:members [{:status "passed"} {:status "passed"} {:status "passed"}
                                                       {:status "refused" :error {:error_code "card-test.missing-inputs"}}]
                                             :sent?   true}
                                   :history [nil nil nil {:error_code "card-test.missing-inputs"}]}]
                  (try
                    (testing "premise: the admin's suite run refused the last member with a message"
                      (is (=? [nil nil nil {:message string?}] (:history (observe! :crowberto)))))
                    (testing "rasta, with unrestricted view-data and native queries on the Database and no impersonation, may run the tests"
                      (mt/with-no-data-perms-for-all-users!
                        (mt/with-group-for-user [group :rasta]
                          (mt/with-db-perms-for-group! group db-id {:perms/view-data      :unrestricted
                                                                    :perms/create-queries :query-builder-and-native
                                                                    :perms/transforms     :yes}
                            (mt/with-data-analyst-role! (mt/user->id :rasta)
                              (is (=? may-run (observe! :rasta))))))))
                    (testing "rasta, impersonated on another Database, may run the tests"
                      (impersonation.util-test/with-impersonations! {:impersonations [{:db-id other-db-id :attribute "role_attr"}]
                                                                     :attributes     {"role_attr" "limited_role"}}
                        (perms/set-database-permission! &group db-id :perms/transforms :yes)
                        (mt/with-data-analyst-role! (mt/user->id :rasta)
                          (is (=? may-run (observe! :rasta))))))
                    (testing "rasta, impersonated on the Database"
                      (impersonation.util-test/with-impersonations! {:impersonations [{:db-id db-id :attribute "role_attr"}]
                                                                     :attributes     {"role_attr" "limited_role"}}
                        (perms/set-database-permission! &group db-id :perms/transforms :yes)
                        (mt/with-data-analyst-role! (mt/user->id :rasta)
                          (let [runs-before (t2/count :model/DataTestRun)
                                seen        (observe! :rasta)]
                            (testing "may run none of the tests"
                              (is (= [false false false] (:may-run seen))))
                            (testing "is refused each run with the typed 403, and nothing reaches the warehouse"
                              (is (= (for [prefix ["card-test" "segment-test" "transform-test"]]
                                       {:status 403 :body {:error-code (str prefix ".impersonated-user")} :sent? false})
                                     (:runs seen))))
                            (testing "is refused a run of a test he may not read, or that does not exist, without the typed code"
                              (let [{:keys [result sent]}
                                    (with-recorder! #(mt/with-non-admin-groups-no-root-collection-perms
                                                       (mt/user-http-request :rasta :post 403 (first run-paths))))]
                                (is (= "You don't have permissions to do that." result))
                                (is (= [] sent)))
                              (is (= "Not found." (mt/user-http-request :rasta :post 404
                                                                        (str "ee/card-test/" Integer/MAX_VALUE "/run")))))
                            (testing "finds every member of a suite run forbidden, with no error, and nothing reaches the warehouse"
                              (is (= {:members (repeat 4 {:status "forbidden"}) :sent? false}
                                     (:suite seen))))
                            (testing "reads no member's error in the suite's history"
                              (is (= [nil nil nil nil] (:history seen))))
                            (is (= runs-before (t2/count :model/DataTestRun)) "no run is recorded")
                            (testing "control: an admin may run the tests, and reads the history's error"
                              (is (=? may-run (observe! :crowberto))))))))
                    (finally
                      (t2/delete! :model/DataTestRun :test_id [:in [card-test-id refused-id segment-test-id
                                                                    transform-test-id]])))))))))))))

(deftest data-test-run-with-no-current-user-is-refused-test
  (mt/with-premium-features #{:transforms-testing :transforms-basic}
    (do-with-unreachable-postgres
     (fn [db-id]
       (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (lib/native-query
                                                                     (lib-be/application-database-metadata-provider db-id)
                                                                     card-sql)}
                      :model/CardTest {test-id :id} {:card_id      card-id
                                                     :inputs       [sql-input]
                                                     :expectations [output-expectation]}]
         (let [card      (t2/select-one :model/Card :id card-id)
               card-test (t2/select-one :model/CardTest :id test-id)]
           (testing "a run with no current user is refused with a 403, sends nothing and records no run"
             (let [{:keys [result sent roles]}
                   (with-recorder! #(try (data-testing.runner/run-test! :card card card-test)
                                         (catch clojure.lang.ExceptionInfo e
                                           {:status-code (:status-code (ex-data e))})))]
               (is (= {:status-code 403} result))
               (is (= [] sent))
               (is (= [] roles))
               (is (zero? (t2/count :model/DataTestRun :test_id test-id)))))
           (testing "control: the same run as an admin passes"
             (try
               (is (= :passed (:status (:result (with-recorder! #(data-testing.test-util/run-as-admin! :card card card-test))))))
               (finally
                 (t2/delete! :model/DataTestRun :test_id test-id))))))))))

(defn- strpos-bindings
  "The string and the substring that the sent statement `sql`, with `params`, passes to its `strpos` call, written
  `strpos(?, ?)` or `POSITION(? IN ?)`, or nil when it holds neither."
  [sql params]
  (cond
    (str/includes? sql "strpos(?, ?)")     {:string (first params) :substring (second params)}
    (str/includes? sql "POSITION(? IN ?)") {:string (second params) :substring (first params)}))

(deftest data-test-binds-each-parameter-to-its-placeholder-test
  (mt/with-premium-features #{:transforms-testing :transforms-basic}
    (do-with-unreachable-postgres
     (fn [db-id]
       (let [mp    (lib-be/application-database-metadata-provider db-id)
             query (as-> (lib/native-query mp "SELECT strpos({{a}}, {{b}}) AS id FROM public.orders") q
                     (lib/with-template-tags q (mapv #(assoc % :default ({"a" "abcdef" "b" "cd"} (:name %)))
                                                     (lib/template-tags q))))]
         (testing "premise: the card's query compiles to strpos(?, ?) with the string, then the substring"
           (is (= ["SELECT strpos(?, ?) AS id FROM public.orders" ["abcdef" "cd"]]
                  ((juxt :query (comp vec :params)) (qp.compile/compile query)))))
         (mt/with-temp [:model/Card     {card-id :id} {:dataset_query query}
                        :model/CardTest {test-id :id} {:card_id      card-id
                                                       :inputs       [sql-input]
                                                       :expectations [output-expectation]}]
           (let [{:keys [result sent params]}
                 (with-recorder! #(data-testing.test-util/run-as-admin! :card
                                                                        (t2/select-one :model/Card :id card-id)
                                                                        (t2/select-one :model/CardTest :id test-id)))
                 bindings (keep identity (map strpos-bindings sent params))]
             (testing "control: the run passes and sends the query under test"
               (is (= :passed (:status result)) (pr-str result))
               (is (seq bindings) (pr-str sent)))
             (testing "every statement holding the call passes it the string, then the substring, as the card does"
               (is (every? #{{:string "abcdef" :substring "cd"}} bindings)
                   (pr-str (map vector sent params)))))))))))
