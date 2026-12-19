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
   [metabase-enterprise.data-testing.models.card-test :as data-testing.models.card-test]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.subject :as data-testing.subject]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.impersonation.driver :as impersonation.driver]
   [metabase-enterprise.impersonation.util-test :as impersonation.util-test]
   [metabase.actions.models :as actions.models]
   [metabase.collections.models.collection :as collection]
   [metabase.driver :as driver]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.test-util :as perms.tu]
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

(def ^:private unreachable-details
  {:host "127.0.0.1" :port 1 :dbname "unreachable" :user "nobody"})

(defn- do-with-unreachable-postgres!
  "Calls `f` with the id of a `:postgres` Database whose details, and those of its writable connection, point at a
  closed port, holding the table `public.orders` with the integer column `id` in its metadata. Its default login is
  reported to change no table, since the database cannot be asked."
  [f]
  (mt/with-temp [:model/Database {db-id :id} {:engine             :postgres
                                              :details            unreachable-details
                                              :write_data_details (data-testing.test-util/writable-copy
                                                                   unreachable-details)}
                 :model/Table    {table-id :id} {:db_id db-id :schema "public" :name "orders" :active true}
                 :model/Field    _ {:table_id table-id :name "id" :base_type :type/Integer :database_type "int4"}]
    ;; `with-redefs`: a multimethod, and the API request happens on a server thread.
    (with-redefs [driver/current-user-table-privileges (constantly [])]
      (f db-id))))

(def ^:private no-op-connection
  "A connection that implements no method, so any use of it throws."
  (reify java.sql.Connection))

(defn- with-recorder!
  "Calls `thunk` with the warehouse replaced by a recorder, whose default login may change no table. Returns
  `{:result :sent :params :roles :databases}`: what `thunk` returned or `{:thrown message}`, each statement handed to
  the warehouse in order, the parameters bound to each, the impersonation role of the current user at each connection
  checkout, as `set-role-if-supported!` computes it outside a query, and the id of the Database of each connection
  checkout."
  [thunk]
  (let [databases (atom [])
        sent   (atom [])
        params (atom [])
        roles  (atom [])
        record (fn [sql statement-params]
                 (swap! sent conj sql)
                 (swap! params conj (vec statement-params)))]
    ;; `with-redefs`: these are multimethods, and the API run happens on a server thread.
    (with-redefs [driver/do-with-test-connection (fn [_driver database f]
                                                   (swap! databases conj (:id database))
                                                   (swap! roles conj (impersonation.driver/connection-impersonation-role
                                                                      database))
                                                   (f no-op-connection))
                  driver/execute-on-connection!  (fn [_driver _conn [sql statement-params]]
                                                   (record sql statement-params)
                                                   {:rows-affected 0})
                  driver/query-on-connection     (fn [_driver _conn [sql statement-params] _opts]
                                                   (record sql statement-params)
                                                   {:columns [{:name "id" :database_type "int4"}] :rows []})
                  driver/current-user-table-privileges (constantly [])]
      {:result (try (thunk) (catch Exception e {:thrown (ex-message e)}))
       :sent   @sent
       :params @params
       :roles  @roles
       :databases @databases})))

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
   ;; Random: several users save a test of one card.
   :name         (mt/random-name)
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
  (data-testing.test-util/with-test-features #{:advanced-permissions :transforms-testing :transforms-basic}
    (do-with-unreachable-postgres!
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
  (data-testing.test-util/with-test-features #{:transforms-testing :transforms-basic}
    (do-with-unreachable-postgres!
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

(def ^:private test-type
  "The `test_type` of a run of a test of each model."
  {:model/CardTest      "card"
   :model/TransformTest "transform"
   :model/SegmentTest   "segment"
   :model/MeasureTest   "measure"})

(deftest impersonated-user-cannot-save-or-run-a-test-of-any-subject-test
  (data-testing.test-util/with-transforms-enabled #{:advanced-permissions :transforms-testing :transforms-basic}
    (do-with-unreachable-postgres!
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
                                                                      :expectations [output-expectation]}
                        :model/Measure       {measure-id :id}        (data-testing.test-util/measure-on table-id "orders")
                        :model/MeasureTest   {measure-test-id :id}   {:measure_id   measure-id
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
                                 ["measure-test" :model/MeasureTest
                                  [[:post "ee/measure-test" {:measure_id measure-id :name "t" :inputs [sql-input]
                                                             :expectations [output-expectation]}]
                                   [:put (str "ee/measure-test/" measure-test-id)
                                    {:inputs [(update sql-input :sql str ", 3 AS other")]}]
                                   [:post (str "ee/measure-test/" measure-test-id "/run")]]]
                                 ["card-test" :model/CardTest
                                  [[:put (str "ee/card-test/" card-test-id)
                                    {:expectations [(assoc output-expectation :name "changed")]}]]]]
                       ;; Sends the request with the warehouse replaced by a recorder, and keeps the id of a test it
                       ;; creates, to delete it after.
                       ;; `status` is the HTTP status the response must have, none when `nil`.
                       request! (fn [model user method path body status]
                                  (let [recorded (with-recorder! #(apply mt/user-http-request user method
                                                                         (concat (when status [status])
                                                                                 [path]
                                                                                 (when body [body]))))]
                                    (when-let [id (and (= :post method) (not (str/ends-with? path "/run"))
                                                       (:id (:result recorded)))]
                                      (swap! created conj [model id]))
                                    recorded))]
                   (try
                     (doseq [[prefix model prefix-requests] requests
                             [method path body]             prefix-requests]
                       (testing (str (u/upper-case-en (name method)) " " path)
                         (testing "rasta is refused, and nothing reaches the warehouse"
                           (let [{:keys [result sent roles]} (request! model :rasta method path body 403)]
                             (is (= (str prefix ".impersonated-user") (:error-code result)) (pr-str result))
                             (is (= [] sent))
                             (is (= [] roles))))
                         (testing "control: an admin's same request succeeds"
                           (let [{:keys [result sent]} (request! model :crowberto method path body nil)]
                             (if (str/ends-with? path "/run")
                               (do (is (= "passed" (:status result)) (pr-str result))
                                   (is (seq sent)))
                               (is (pos-int? (:id result)) (pr-str result)))))))
                     (finally
                       (doseq [[model id] @created]
                         (t2/delete! model :id id))
                       ;; The admin's creations and updates, through the API, record Revisions.
                       (doseq [[model id] (concat [[:model/CardTest card-test-id]
                                                   [:model/TransformTest transform-test-id]
                                                   [:model/SegmentTest segment-test-id]
                                                   [:model/MeasureTest measure-test-id]]
                                                  @created)]
                         (t2/delete! :model/DataTestRun :test_type (test-type model) :test_id id)
                         (t2/delete! :model/Revision :model (name model) :model_id id))))))))))))))

(deftest impersonated-user-cannot-run-a-data-test-in-a-suite-or-revert-one-test
  (data-testing.test-util/with-test-features #{:advanced-permissions :transforms-testing :transforms-basic}
    (do-with-unreachable-postgres!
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

(defn- history-errors
  "The error of each member of the history entry of the suite `suite-id` for the run `run-id`, as `user` reads it."
  [user suite-id run-id]
  (->> (mt/user-http-request user :get 200 (str "ee/test-suite/" suite-id "/runs"))
       :data
       (some #(when (= run-id (:id %)) %))
       :members
       (mapv :error)))

(deftest impersonated-user-cannot-save-or-run-an-action-test-test
  (data-testing.test-util/with-test-features #{:advanced-permissions :transforms-testing :writable-connection}
    (do-with-unreachable-postgres!
     (fn [db-id]
       ;; Actions are on, and the action has a writable connection: a test of an action is refused without one.
       (t2/update! :model/Database :id db-id
                   {:settings           (assoc (t2/select-one-fn :settings :model/Database :id db-id)
                                               :database-enable-actions true)
                    :write_data_details (data-testing.test-util/writable-copy
                                         (t2/select-one-fn :details :model/Database :id db-id))})
       (mt/with-db (t2/select-one :model/Database :id db-id)
         (data-testing.test-util/with-data-actions-root-read-access
           (mt/with-temp [:model/TestSuite {suite-id :id} {}
                          :model/Database  {other-db-id :id} {}]
             (let [action-id (:id (first (actions.models/create-actions!
                                          [{:type          :query
                                            :name          "Bump the ids"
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
                                 (with-recorder! #(perms.tu/with-restored-perms!
                                                    (perms/revoke-collection-permissions!
                                                     (perms-group/all-users)
                                                     (assoc collection/root-collection :namespace "data-actions"))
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
                   (actions.models/delete-actions! [action-id])))))))))))

(deftest measure-test-impersonation-control-and-row-effects-test
  (data-testing.test-util/with-test-features #{:advanced-permissions :transforms-testing}
    (do-with-unreachable-postgres!
     (fn [db-id]
       (let [table-id (t2/select-one-pk :model/Table :db_id db-id)]
         ;; Outside `mt/with-db`: the default attributes of a temporary Measure name a test-data Table.
         (mt/with-temp [:model/Database    {other-db-id :id}  {}
                        :model/Measure     {measure-id :id}   (data-testing.test-util/measure-on table-id "orders")
                        :model/MeasureTest {test-id :id}      {:measure_id   measure-id
                                                               :name         "saved"
                                                               :inputs       [sql-input]
                                                               :expectations [output-expectation]}]
           (mt/with-db (t2/select-one :model/Database :id db-id)
             (let [path    (str "ee/measure-test/" test-id)
                   body    {:measure_id measure-id :name "t" :inputs [sql-input] :expectations [output-expectation]}
                   inputs  {:inputs [(assoc sql-input :sql "SELECT 2 AS id")]}
                   created (atom [])
                   ;; Sends the request with the warehouse replaced by a recorder, and keeps the id of a test it creates.
                   ;; `status` is the HTTP status the response must have, none when `nil`.
                   request! (fn [method request-path request-body status]
                              (let [recorded (with-recorder! #(apply mt/user-http-request :rasta method
                                                                     (concat (when status [status])
                                                                             [request-path]
                                                                             (when request-body [request-body]))))]
                                (when-let [id (and (= "ee/measure-test" request-path) (:id (:result recorded)))]
                                  (swap! created conj id))
                                recorded))]
               (try
                 (testing "control: rasta, impersonated on another Database, creates a test, changes its inputs and runs it"
                   (impersonation.util-test/with-impersonations! {:impersonations [{:db-id other-db-id :attribute "role_attr"}]
                                                                  :attributes     {"role_attr" "limited_role"}}
                     (perms/set-database-permission! &group db-id :perms/view-data :unrestricted)
                     (perms/set-database-permission! &group db-id :perms/create-queries :query-builder-and-native)
                     (mt/with-data-analyst-role! (mt/user->id :rasta)
                       (is (pos-int? (:id (:result (request! :post "ee/measure-test" body nil)))))
                       (is (= test-id (:id (:result (request! :put path inputs nil)))))
                       (let [{:keys [result sent]} (request! :post (str path "/run") nil nil)]
                         (is (= "passed" (:status result)) (pr-str result))
                         (is (seq sent))))))
                 ;; The table of `impersonated-user-cannot-save-or-run-a-test-of-any-subject-test` checks the refusals
                 ;; of a create, an update and a run; here, that a refused update leaves the inputs, and that a rename
                 ;; is not refused.
                 (impersonation.util-test/with-impersonations! {:impersonations [{:db-id db-id :attribute "role_attr"}]
                                                                :attributes     {"role_attr" "limited_role"}}
                   (mt/with-data-analyst-role! (mt/user->id :rasta)
                     (testing "the update of the inputs is refused with a 403"
                       (request! :put path (update-in inputs [:inputs 0 :sql] str ", 3 AS other") 403))
                     (is (= "SELECT 2 AS id" (:sql (first (t2/select-one-fn :inputs :model/MeasureTest :id test-id))))
                         "the refused update leaves the inputs as they were")
                     (testing "a rename by rasta succeeds"
                       (is (= "renamed" (:name (:result (request! :put path {:name "renamed"} nil)))))
                       (is (= "renamed" (t2/select-one-fn :name :model/MeasureTest :id test-id))))))
                 (finally
                   (t2/delete! :model/DataTestRun :test_type "measure" :test_id [:in (conj @created test-id)])
                   (t2/delete! :model/Revision :model "MeasureTest" :model_id [:in (conj @created test-id)])
                   (t2/delete! :model/MeasureTest :id [:in (conj @created 0)])))))))))))

(defn- seen-by!
  "What `user` gets, with the warehouse replaced by a recorder: whether they may run each of `tests`, `[model id]`
  pairs, as their `:can_query` answers; the HTTP status and body of each of `run-paths`, and whether the run sent
  anything; the status and error of each member of a run of the suite `suite-id`, and whether it sent anything; and the
  error of each member of the suite's history entry for the run `history-run-id`, and of the entry for the run they
  started here."
  [user tests run-paths suite-id history-run-id]
  (let [sent? (comp boolean seq :sent)
        suite (with-recorder! #(mt/user-http-request user :post 200 (str "ee/test-suite/" suite-id "/run")))]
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
     :history     (history-errors user suite-id history-run-id)
     :own-history (history-errors user suite-id (:id (:result suite)))}))

(deftest impersonated-user-may-not-run-a-data-test-test
  (data-testing.test-util/with-transforms-enabled #{:advanced-permissions :transforms-testing :transforms-basic}
    (do-with-unreachable-postgres!
     (fn [db-id]
       (do-with-unreachable-postgres!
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
                      refusal     [nil nil nil {:error_code "card-test.missing-inputs"}]
                      ;; the history shows a member's error only to an admin or to the user who started that suite run
                      may-run     {:may-run     [true true true]
                                   :runs        (repeat 3 {:status 200 :body {:status "passed"} :sent? true})
                                   :suite       {:members [{:status "passed"} {:status "passed"} {:status "passed"}
                                                           {:status "refused" :error {:error_code "card-test.missing-inputs"}}]
                                                 :sent?   true}
                                   :history     [nil nil nil nil]
                                   :own-history refusal}]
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
                                ;; a suite run he started while he could run the tests, and read its error
                                own-run     (t2/select-one-pk :model/TestSuiteRun
                                                              :suite_id suite-id :initiated_by (mt/user->id :rasta)
                                                              {:order-by [[:id :asc]]})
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
                            (testing "reads no member's error in the suite's history, not even of a suite run he started"
                              (is (= [nil nil nil nil] (:history seen) (:own-history seen)))
                              (is (pos-int? own-run))
                              (is (= [nil nil nil nil] (history-errors :rasta suite-id own-run))))
                            (is (= runs-before (t2/count :model/DataTestRun)) "no run is recorded")
                            (testing "control: an admin may run the tests, and reads the history's error"
                              (is (=? (assoc may-run :history refusal) (observe! :crowberto)))
                              (is (=? refusal (history-errors :crowberto suite-id own-run))))))))
                    (finally
                      (t2/delete! :model/DataTestRun :test_id [:in [card-test-id refused-id segment-test-id
                                                                    transform-test-id]])))))))))))))

(deftest data-test-run-with-no-current-user-is-refused-test
  (data-testing.test-util/with-test-features #{:transforms-testing :transforms-basic}
    (do-with-unreachable-postgres!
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
  (data-testing.test-util/with-test-features #{:transforms-testing :transforms-basic}
    (do-with-unreachable-postgres!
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

;;; ----------------------------- A permission answer and the run it licenses must agree -----------------------------

(defn- venues-rows-input
  "An input standing in for the venues table of the current driver with one venue."
  []
  [{:table   (data-testing.test-util/table-ref :venues)
    :format  "rows"
    :columns [{:name "id" :cast_type "INTEGER"} {:name "name" :cast_type "VARCHAR"} {:name "price" :cast_type "INTEGER"}]
    :rows    [{"id" 1 "name" "One" "price" 1}]}])

(def ^:private passes-on-the-recorder
  "An `empty` expectation that passes on the recorder, whose queries return no row."
  [{:type "empty" :name "no other venue" :sql "SELECT * FROM {{output}} WHERE id <> 1"}])

(defn- venues-query
  "A query selecting the id, name and price of the venues table of the current test Database."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/with-fields [(lib.metadata/field mp (mt/id :venues :id))
                          (lib.metadata/field mp (mt/id :venues :name))
                          (lib.metadata/field mp (mt/id :venues :price))]))))

(defn- do-with-database-b!
  "Calls `f` with `{:db-a :db-b :query-a :query-b :coll-id}`, as a user who is a data analyst and who views every table
  of database A and of database B, a copy of A, with native queries on A and the query builder alone on B. Such a user
  may run a card on B and may not run a test of it, which needs native queries on B. `f` runs as no user in
  particular."
  [f]
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-data-analyst-role! (mt/user->id :lucky)
        (perms.tu/with-no-data-perms-for-all-users!
          (mt/with-temp [:model/Collection {coll-id :id} {}]
            (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
            (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                          :perms/create-queries :query-builder-and-native}
              (let [db-a    (mt/id)
                    query-a (venues-query)]
                (mt/with-temp-copy-of-db
                  (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                                :perms/create-queries :query-builder}
                    (f {:db-a db-a :db-b (mt/id) :query-a query-a :query-b (venues-query) :coll-id coll-id})))))))))))

(defn- run-suite-of-two-cards-as-lucky!
  "Runs as lucky, through the API, a suite of a test of a card on database A and a test of a second card on A, with
  `edit-when` saying when the second card's query is changed to the venues of database B: `:never`, `:before-suite`, or
  `:during-first-member`, when the suite starts to run its first member. Returns [[with-recorder!]]'s map, its
  `:result` the response, with `:second-runs`, the number of runs recorded under the second test, and `:history`, the
  members of the suite's newest run as crowberto reads them in its history."
  [edit-when {:keys [query-a query-b coll-id]}]
  (mt/with-temp [:model/Card      {card-1 :id}        {:name "First" :collection_id coll-id :dataset_query query-a}
                 :model/Card      {card-2 :id}        {:name "Second" :collection_id coll-id :dataset_query query-a}
                 :model/CardTest  {eid-1 :entity_id}  {:card_id card-1 :name "First" :inputs (venues-rows-input)
                                                       :expectations passes-on-the-recorder}
                 :model/CardTest  {eid-2 :entity_id
                                   test-2 :id}        {:card_id card-2 :name "Second" :inputs (venues-rows-input)
                                                       :expectations passes-on-the-recorder}
                 :model/TestSuite {suite-id :id}      {}]
    (data-testing.test-util/add-members! suite-id [[:card eid-1] [:card eid-2]])
    (let [edit!       #(t2/update! :model/Card :id card-2 {:dataset_query query-b})
          run-test!   (mt/original-fn #'data-testing.runner/run-test!)
          first-run?  (atom true)]
      (when (= :before-suite edit-when)
        (edit!))
      (mt/with-model-cleanup [:model/DataTestRun :model/TestSuiteRun]
        (mt/with-dynamic-fn-redefs [data-testing.runner/run-test!
                                    (fn [& args]
                                      (when (and (= :during-first-member edit-when) (first (reset-vals! first-run? false)))
                                        (edit!))
                                      (apply run-test! args))]
          (assoc (with-recorder! #(mt/user-http-request :lucky :post 200 (str "ee/test-suite/" suite-id "/run")))
                 :second-runs (t2/count :model/DataTestRun :test_type "card" :test_id test-2)
                 :history     (-> (mt/user-http-request :crowberto :get 200 (str "ee/test-suite/" suite-id "/runs"))
                                  :data first :members)))))))

(deftest suite-run-does-not-run-a-member-on-a-database-its-permission-answer-was-not-for-test
  (mt/test-driver :postgres
    (do-with-database-b!
     (fn [{:keys [db-a db-b] :as setup}]
       (testing "control: with no edit, both members run on database A and pass"
         (let [{:keys [result databases]} (run-suite-of-two-cards-as-lucky! :never setup)]
           (is (=? {:status "passed" :members [{:status "passed"} {:status "passed"}]} result) (pr-str result))
           (is (= [db-a db-a] databases))))
       (testing "control: with the second card on database B before the suite starts, the user may not run it, so the second member is forbidden and nothing is sent to B"
         (let [{:keys [result databases]} (run-suite-of-two-cards-as-lucky! :before-suite setup)]
           (is (=? {:status "failed" :members [{:status "passed"} {:status "forbidden"}]} result) (pr-str result))
           (is (not (some #{db-b} databases)) (pr-str {:databases databases :db-b db-b}))))
       (testing "the second card moved to database B while the first member runs: the second member is forbidden and nothing is sent to B"
         (let [{:keys [result databases second-runs history]} (run-suite-of-two-cards-as-lucky! :during-first-member setup)]
           (is (=? {:status "failed" :members [{:status "passed"} {:status "forbidden"}]} result) (pr-str result))
           (is (not (some #{db-b} databases)) (pr-str {:databases databases :db-b db-b}))
           (testing "the forbidden member carries no error and no run, and no run is recorded under its test"
             (is (not-any? #(contains? (second (:members result)) %) [:error :data_test_run_id]) (pr-str result))
             (is (= 0 second-runs)))
           (testing "another reader, an admin, sees the member forbidden in the suite's history, with no error"
             (is (=? [{:status "passed"} {:status "forbidden"}] history) (pr-str history))
             (is (not-any? #(contains? % :error) history) (pr-str history)))))))))

(defn- with-stable-temp-names
  "`statements` with each generated temp table name replaced by `temp_<n>`, `n` its order of first appearance."
  [statements]
  (let [names (atom {})]
    (mapv #(str/replace % #"mb_test_[0-9a-f]{32}"
                        (fn [temp] (or (@names temp)
                                       ((swap! names assoc temp (str "temp_" (count @names))) temp))))
          statements)))

(defn- run-card-test-as!
  "Runs as `user`, through the API, a test of a card on database A, with `edit-when` saying when the card's query is
  changed to the venues of database B: `:never`, `:before-request`, or `:between-check-and-run`, after the endpoint has
  checked that the user may run the test and as it loads the card to run. Returns [[with-recorder!]]'s map, its `:result`
  the response's `:status` and `:body`, with `:runs`, the number of runs recorded under the test."
  [user edit-when {:keys [query-a query-b coll-id]}]
  (mt/with-temp [:model/Card     {card-id :id} {:name "Only" :collection_id coll-id :dataset_query query-a}
                 :model/CardTest {test-id :id} {:card_id card-id :name "Only" :inputs (venues-rows-input)
                                                :expectations passes-on-the-recorder}]
    (let [edit!         #(t2/update! :model/Card :id card-id {:dataset_query query-b})
          testable-card (mt/original-fn #'data-testing.models.card-test/testable-card)]
      (when (= :before-request edit-when)
        (edit!))
      (mt/with-model-cleanup [:model/DataTestRun]
        (mt/with-dynamic-fn-redefs [data-testing.models.card-test/testable-card
                                    (fn [& args]
                                      (when (= :between-check-and-run edit-when)
                                        (edit!))
                                      (apply testable-card args))]
          (assoc (with-recorder! #(select-keys (mt/user-http-request-full-response user :post (str "ee/card-test/" test-id "/run"))
                                               [:status :body]))
                 :runs (t2/count :model/DataTestRun :test_type "card" :test_id test-id)))))))

(defn- run-card-test-as-lucky!
  "[[run-card-test-as!]] as lucky."
  [edit-when setup]
  (run-card-test-as! :lucky edit-when setup))

(deftest card-test-run-does-not-run-on-a-database-its-permission-answer-was-not-for-test
  (mt/test-driver :postgres
    (do-with-database-b!
     (fn [{:keys [db-a db-b] :as setup}]
       (testing "control: with no edit, the run is a 200 that passes on database A"
         (let [{:keys [result databases sent runs]} (run-card-test-as-lucky! :never setup)]
           (is (=? {:status 200 :body {:status "passed"}} result) (pr-str result))
           (is (= [db-a] databases))
           (is (= 1 runs))
           (testing "and sends the warehouse what an admin's run of the same test sends"
             (let [admin (run-card-test-as! :crowberto :never setup)]
               (is (=? {:status 200 :body {:status "passed"}} (:result admin)))
               (is (seq sent))
               (is (= (with-stable-temp-names (:sent admin)) (with-stable-temp-names sent)))))))
       (testing "control: with the card on database B before the request, the run is a 403 and nothing is sent to B"
         (let [{:keys [result databases]} (run-card-test-as-lucky! :before-request setup)]
           (is (= 403 (:status result)) (pr-str result))
           (is (not (some #{db-b} databases)) (pr-str {:databases databases :db-b db-b}))))
       (testing "the card moved to database B between the endpoint's permission check and its load of the card: a 403, and nothing is sent to B"
         (let [{:keys [result databases runs]} (run-card-test-as-lucky! :between-check-and-run setup)]
           (is (= 403 (:status result)) (pr-str result))
           (is (not (some #{db-b} databases)) (pr-str {:databases databases :db-b db-b}))
           (testing "the body is the generic permission refusal, and no run is recorded"
             (is (= "You don't have permissions to do that." (:body result)))
             (is (= 0 runs)))))))))

(deftest a-run-check-costs-an-admin-no-statement-and-a-non-admin-the-same-on-any-database-test
  (mt/with-temp [:model/Database {one-table-db :id} {:engine :postgres}
                 :model/Table    _                  {:db_id one-table-db :schema "public" :name "a" :active true}]
    (let [statements (fn [user thunk]
                       (mt/with-test-user user
                         (thunk)
                         (t2/with-call-count [call-count]
                           (thunk)
                           (call-count))))
          ;; The statements the run's check adds to the impersonation check, which precedes it.
          added      (fn [user db-id]
                       (- (statements user #(try (#'data-testing.runner/check-runnable db-id)
                                                 (catch clojure.lang.ExceptionInfo _)))
                          (statements user #(data-testing.subject/check-not-impersonated db-id))))]
      (testing "premise: rasta may run on both databases, so the check reads the same things on each"
        (is (= #{(mt/id) one-table-db}
               (mt/with-test-user :rasta
                 (data-testing.runner/runnable-database-ids [(mt/id) one-table-db])))))
      (testing "an admin: none"
        (is (= 0 (added :crowberto (mt/id)))))
      (testing "a non-admin: some, and as many on a database of one table as on the test database"
        (is (pos? (added :rasta (mt/id))))
        (is (= (added :rasta one-table-db) (added :rasta (mt/id))))))))
