(ns metabase-enterprise.data-testing.test-util
  "Helpers shared by the data-testing tests."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [malli.error :as me]
   [medley.core :as m]
   [metabase-enterprise.data-testing.models.test-suite :as test-suite]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.remote-sync.content :as remote-sync.content]
   [metabase.collections.models.collection :as collection]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.measure :as lib.schema.measure]
   [metabase.permissions.models.permissions :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.test-util :as perms.tu]
   [metabase.test :as mt]
   [metabase.util.malli.registry :as mr]
   [next.jdbc]
   [toucan2.core :as t2]))

(defn cast-types
  "An integer and a text `cast_type` the current driver accepts as a `CAST` target.

  A test's declared types are raw SQL, so a fixture has to spell them the way the warehouse under test does."
  []
  (case driver/*driver*
    :mysql              ["SIGNED" "CHAR(50)"]
    :sqlserver          ["int" "nvarchar(50)"]
    ;; ClickHouse casts NULL only to a nullable type
    :clickhouse         ["Nullable(Int32)" "Nullable(String)"]
    :bigquery-cloud-sdk ["INT64" "STRING"]
    ["INTEGER" "VARCHAR(50)"]))

(defn count-cast-type
  "The `cast_type` of an expected `COUNT` value. ClickHouse counts as `UInt64`, which shares no type with a signed
  integer, so comparing the count with a signed integer fails."
  []
  (if (= :clickhouse driver/*driver*)
    "UInt64"
    (first (cast-types))))

(defn table-ref
  "The `{:schema :name}` of the test-data table `table-key` of the current driver, as compiled SQL references it."
  [table-key]
  (let [{:keys [schema name]} (lib.metadata/table (mt/metadata-provider) (mt/id table-key))]
    {:schema schema :name name}))

(defn qualified
  "`schema.name` for native SQL, or `name` alone when `schema` is blank (a MySQL table has none). With `table-key`
  alone, the schema and name are those of that test-data table."
  ([table-key]
   (let [{:keys [schema name]} (table-ref table-key)]
     (qualified schema name)))
  ([schema name]
   (if (str/blank? schema)
     name
     (str schema "." name))))

(defn table-query
  "An MBQL query of the test-data table `table-key`."
  [table-key]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id table-key)))))

(defn column
  "The column of `query` for the field `table-key`.`field-key`, through an implicit join when it is on another table."
  [query table-key field-key]
  (let [field-id (mt/id table-key field-key)]
    (m/find-first #(= field-id (:id %)) (lib/visible-columns query))))

(defn id+name
  "An `id` and a `name` column, typed as the current driver spells an integer and a text type."
  []
  (let [[int-type text-type] (cast-types)]
    [{:name "id" :cast_type int-type}
     {:name "name" :cast_type text-type}]))

(defn data-test-drivers
  "The test drivers that run data tests."
  []
  (mt/normal-drivers-with-feature :transforms/testing))

(def data-analyst-features
  "The premium features with which a data analyst can open transform tests."
  ;; advanced-permissions: the Data Analyst role only opens Data Studio while the plan includes it
  #{:advanced-permissions :transforms-basic :transforms-testing})

(defn refusal
  "The `:error-type` and message of the refusal that `thunk` throws, with the entries of its ex-data under
  `data-keys`, or nil when `thunk` does not throw."
  [thunk & data-keys]
  (try
    (thunk)
    nil
    (catch clojure.lang.ExceptionInfo e
      (merge {:error-type (:error-type (ex-data e))
              :message    (ex-message e)}
             (select-keys (ex-data e) data-keys)))))

(defn unreadable-statement-message
  "The message of the `unreadable-statement` refusal of the SQL of `whose`, `the query under test` or
  `expectation \"<name>\"`, for the command words `words`, a string."
  [whose words]
  (str "The SQL of " whose " holds statement(s) that the test cannot read: " words ". The test cannot find the "
       "tables that such a statement names, so it cannot put test tables in their place. A test cannot run such a "
       "statement; remove it."))

(defn unreadable-input-statement-message
  "The message of the `unreadable-statement` refusal of the SQL of the input for the table labelled `table`, for the
  command words `words`, a string."
  [table words]
  (str "The SQL of the test input for " table " holds statement(s) that the test cannot read: " words ". A test "
       "cannot run such a statement; remove it."))

(defn execute-on-test-data!
  "Executes `sql` on the current driver's test-data database, outside any data test, on its writable connection when
  one is configured, and returns its rows."
  [sql]
  (driver.conn/with-write-connection
    (sql-jdbc.execute/do-with-connection-with-options
     driver/*driver* (mt/id) nil
     (fn [^java.sql.Connection conn]
       (next.jdbc/execute! conn [sql])))))

(defn do-with-counted-procedure!
  "Calls `f` with `called?`, while the Postgres test-data database holds the procedure `data_test_counted_procedure()`.
  `called?` takes no argument and says whether the procedure has run. A rollback does not undo what the procedure
  does, so a run inside a transaction that is rolled back still counts. Drops the procedure afterwards."
  [f]
  (let [drop! (fn []
                (execute-on-test-data! "DROP PROCEDURE IF EXISTS data_test_counted_procedure()")
                (execute-on-test-data! "DROP SEQUENCE IF EXISTS data_test_procedure_calls"))]
    (try
      (drop!)
      (execute-on-test-data! "CREATE SEQUENCE data_test_procedure_calls")
      (execute-on-test-data! (str "CREATE PROCEDURE data_test_counted_procedure() LANGUAGE sql "
                                  "AS $$ SELECT nextval('data_test_procedure_calls') $$"))
      (f #(-> (execute-on-test-data! "SELECT is_called FROM data_test_procedure_calls") first vals first boolean))
      (finally
        (drop!)))))

(defn refusal-or
  "The refusal that `thunk` throws, as [[refusal]] gives it with `data-keys`, or, when `thunk` does not throw, what `f`
  returns for the value of `thunk`. Calls `thunk` once."
  [thunk f & data-keys]
  (let [value (volatile! nil)]
    (or (apply refusal #(vreset! value (thunk)) data-keys)
        (f @value))))

(defn people-rows-input
  "A rows input standing in for Postgres's `public.people`, declaring `column-names` as text, with no rows."
  [& column-names]
  {:table   {:schema "public" :name "people"}
   :format  :rows
   :columns (mapv (fn [column-name] {:name column-name :cast_type "VARCHAR"}) column-names)
   :rows    []})

(defn from-google-segment
  "Segment attributes for a segment on the people table: the people whose source is Google."
  []
  (let [mp (mt/metadata-provider)]
    {:name       "From Google"
     :table_id   (mt/id :people)
     :definition (lib/filter (lib/query mp (lib.metadata/table mp (mt/id :people)))
                             (lib/= (lib.metadata/field mp (mt/id :people :source)) "Google"))}))

(def google-segment-inputs
  "Test inputs for a segment test of [[from-google-segment]]: a people table of one person from Google and one from
  Twitter."
  [{:table   {:schema "public" :name "people"}
    :format  "rows"
    :columns [{:name "id" :cast_type "INTEGER"} {:name "source" :cast_type "VARCHAR"}]
    :rows    [{"id" 1 "source" "Google"} {"id" 2 "source" "Twitter"}]}])

(defn changed-inputs
  "`inputs` with the first input's first row repeated at the end of its rows: inputs that differ from `inputs`, with the
  same tables and columns, so that an edit that sends them is checked again."
  [inputs]
  (update-in (vec inputs) [0 :rows] #(conj (vec %) (first %))))

(def google-segment-expectations
  "Expectations for a segment test of [[from-google-segment]], which pass when the segment keeps no person whose source
  is not Google."
  [{:type "empty" :name "only people from Google" :sql "SELECT * FROM {{output}} WHERE source <> 'Google'"}])

(defn google-segment-inputs-of-driver
  "[[google-segment-inputs]] under the current driver's names for the people table and its columns."
  []
  (let [mp                    (mt/metadata-provider)
        {:keys [schema name]} (lib.metadata/table mp (mt/id :people))
        field-name            #(:name (lib.metadata/field mp (mt/id :people %)))
        [int-type text-type]  (cast-types)
        [id source]           (map field-name [:id :source])]
    [{:table   {:schema schema :name name}
      :format  :rows
      :columns [{:name id :cast_type int-type} {:name source :cast_type text-type}]
      :rows    [{id 1 source "Google"} {id 2 source "Twitter"}]}]))

(defn segment-on
  "Segment attributes for a segment named `segment-name` on the table `table-id`, selecting every row."
  [table-id segment-name]
  (let [mp (mt/metadata-provider)]
    {:name       segment-name
     :definition (lib/filter (lib/query mp (lib.metadata/table mp table-id))
                             (lib/= 1 1))}))

(defn saveable-measure
  "`measure`, Measure attributes, after checking that a user could save its `:definition`. Throws when the Measure
  definition schema refuses it, which `mt/with-temp` and `t2/insert!` do not check."
  [measure]
  (when-let [error (mr/explain ::lib.schema.measure/definition (:definition measure))]
    (throw (ex-info "No user could save this Measure definition" {:measure measure :error (me/humanize error)})))
  measure)

(defn from-google-measure
  "Measure attributes for a measure on the people table: the count of the people whose source is Google."
  []
  (let [mp (mt/metadata-provider)]
    (saveable-measure
     {:name       "Google people"
      :table_id   (mt/id :people)
      :definition (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                      (lib/aggregate (lib/count-where (lib/= (lib.metadata/field mp (mt/id :people :source)) "Google"))))})))

(def google-measure-inputs
  "Test inputs for a measure test of [[from-google-measure]]: a people table of one person from Google and one from
  Twitter."
  google-segment-inputs)

(def google-measure-expectations
  "Expectations for a measure test of [[from-google-measure]], which pass when the measure counts one person."
  [{:type "empty" :name "one person from Google" :sql "SELECT * FROM {{output}} WHERE result IS NULL OR result <> 1"}])

(defn measure-on
  "Measure attributes for a measure named `measure-name` on the table `table-id`, of any Database. The measure
  aggregates every row with `aggregation`, a count by default."
  ([table-id measure-name]
   (measure-on table-id measure-name (lib/count)))
  ([table-id measure-name aggregation]
   (let [mp (lib-be/application-database-metadata-provider (t2/select-one-fn :db_id :model/Table :id table-id))]
     (saveable-measure
      {:name       measure-name
       :definition (lib/aggregate (lib/query mp (lib.metadata/table mp table-id)) aggregation)}))))

(defn empty-definition!
  "Stores an empty definition on the row `id` of `model`, a Segment or a Measure, which the model refuses to save but
  older rows still have."
  [model id]
  (t2/query-one {:update (t2/table-name model) :set {:definition "{}"} :where [:= :id id]}))

(defn allowed
  "A map from each permission that the saved-test permission tests check to false, except `ks`, which map to true."
  [& ks]
  (merge {:read false :read-pk false :run false :create false :update false :write false :write-pk false}
         (zipmap ks (repeat true))))

(defn outcomes
  "Each expectation of the run `result` by name: its status."
  [result]
  (into {} (map (juxt :name :status)) (:expectations result)))

(defn synced-test-ids
  "The ids of the saved tests of `model` whose documents a push would commit."
  [model]
  (into #{}
        (keep (fn [{[row-model id] :row}] (when (= model row-model) id)))
        (vals (remote-sync.content/local-documents))))

(defn do-with-synced-and-unsynced-tables
  "Call `f` with a map of `:synced`, a table published in a synced collection, `:unsynced`, one that is not, and
  `:synced-field` and `:unsynced-field`, a field of each."
  [f]
  (mt/with-temp [:model/Collection        coll           {:name "Synced" :is_remote_synced true :location "/"}
                 :model/Table             synced         {:db_id         (mt/id)
                                                          :name          "synced_table"}
                 :model/Field             synced-field   {:table_id (:id synced) :name "id" :base_type :type/Integer}
                 :model/TableUserSettings _              {:table_id      (:id synced)
                                                          :is_published  true
                                                          :collection_id (:id coll)}
                 :model/Table             unsynced       {:db_id (mt/id) :name "unsynced_table"}
                 :model/Field             unsynced-field {:table_id (:id unsynced) :name "id" :base_type :type/Integer}]
    (f {:synced synced :synced-field synced-field :unsynced unsynced :unsynced-field unsynced-field})))

(defmacro with-transforms-enabled
  "Body with `features` licensed and the transforms setting on."
  [features & body]
  `(with-test-features ~features
     (mt/with-temporary-raw-setting-values [~'transforms-enabled "true"]
       ~@body)))

(defn do-with-data-actions-root-read-access
  "Impl for [[with-data-actions-root-read-access]]."
  [f]
  (perms.tu/with-restored-perms!
    (perms/grant-collection-read-permissions! (perms-group/all-users)
                                              (assoc collection/root-collection :namespace "data-actions"))
    (f)))

(defmacro with-data-actions-root-read-access
  "Body with All Users granted read access to the data actions root, as the actions that `mt/with-actions` creates need."
  [& body]
  `(do-with-data-actions-root-read-access (fn [] ~@body)))

(defn id-transform
  "An MBQL transform selecting `id` from the test table `table` into Postgres's `public.<table>_summary`."
  [table]
  (let [mp (mt/metadata-provider)]
    {:source {:type  :query
              :query (-> (lib/query mp (lib.metadata/table mp (mt/id table)))
                         (lib/with-fields [(lib.metadata/field mp (mt/id table :id))]))}
     :target {:type     "table"
              :schema   "public"
              :name     (str (name table) "_summary")
              :database (mt/id)}}))

(defn renamed-categories
  "The rows of the real `categories` table named `category-name`. An action test that wrote the real table leaves one."
  [category-name]
  (mt/rows (mt/process-query (mt/native-query {:query  "SELECT id FROM categories WHERE name = ?"
                                               :params [category-name]}))))

(defn categories-input
  "An input standing in for the `categories` table with categories 1 `Toy` and 2 `Food`."
  []
  {:table   (table-ref :categories)
   :format  "rows"
   :columns (id+name)
   :rows    [{"id" 1 "name" "Toy"} {"id" 2 "name" "Food"}]})

(defn categories-named
  "An `empty` expectation that categories 1 and 2 are named `name-1` and `name-2`, and that there are no others."
  [name-1 name-2]
  {:type "empty"
   :name (str "1 is " name-1 " and 2 is " name-2)
   :sql  (format (str "SELECT * FROM %s WHERE (id = 1 AND name <> '%s') OR (id = 2 AND name <> '%s')"
                      " OR id NOT IN (1, 2)")
                 (qualified :categories) name-1 name-2)})

(defn renames-category-sql
  "SQL for a query action that renames category `id` to `<name> Shop` in `table`: three lines joined by `line-end`,
  then `tail`."
  [table line-end tail]
  (str "UPDATE " table line-end
       "SET name = concat([[{{name}}, ' ',]] 'Sh', 'op')" line-end
       "WHERE id = {{id}}" tail))

(defn query-action-with-sql
  "What makes the default query action of the actions test helpers run `sql`, which holds its `id` and `name` tags."
  [sql]
  {:dataset_query {:database (mt/id)
                   :type     :native
                   :native   {:query         sql
                              :template-tags {"id"   {:name "id" :display-name "ID" :type :number :required true}
                                              "name" {:name "name" :display-name "Name" :type :text :required false}}}}})

(defn add-members!
  "Make `refs`, `[test-type entity-id]` pairs, the members of the suite `suite-id`, in order."
  [suite-id refs]
  (test-suite/update-test-suite! suite-id {:members (mapv (fn [[test-type eid]] {:test_type test-type :test_entity_id eid})
                                                          refs)}))

(defn member-refs
  "The members of the suite `suite-id`, in order, as `[test-type test-entity-id]`."
  [suite-id]
  (into [] (t2/select-fn-vec (juxt :test_type :test_entity_id) :model/TestSuiteMember
                             {:where [:= :suite_id suite-id] :order-by [[:position :asc]]})))

(defn refusal-type
  "The `:error-type` of the typed refusal `thunk` throws, or nil when it does not throw. Rethrows any other exception."
  [thunk]
  (try
    (thunk)
    nil
    (catch clojure.lang.ExceptionInfo e
      (or (:error-type (ex-data e))
          (throw e)))))

(def ^:private read-only-login
  "The login that [[do-with-writable-connection!]] makes the default login of a database of a driver with a
  [[grant-read-only-login!]] method: it may read the tables that exist when it is granted, and create temporary tables,
  and may change no table."
  "mb_data_test_reader")

(def ^:private read-only-password
  "The password of [[read-only-login]]. SQL Server refuses a password without characters of several kinds."
  "Mb_data_test_reader1!")

(defmulti ^:private grant-read-only-login!
  "Create [[read-only-login]] on the database `database-id` of `driver` if it does not exist, and let it read every
  table that is there now and create temporary tables."
  {:arglists '([driver database-id])}
  (fn [driver _database-id] driver))

(defmethod grant-read-only-login! :postgres
  [driver database-id]
  (sql-jdbc.execute/do-with-connection-with-options
   driver database-id nil
   (fn [^java.sql.Connection conn]
     (next.jdbc/execute! conn [(str "DO $$ BEGIN "
                                    "IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = '" read-only-login "') THEN "
                                    "CREATE ROLE " read-only-login " LOGIN; "
                                    "END IF; END $$")])
     (next.jdbc/execute! conn [(str "ALTER ROLE " read-only-login " PASSWORD '" read-only-password "'")])
     (next.jdbc/execute! conn [(str "DO $$ DECLARE s text; BEGIN "
                                    "EXECUTE format('GRANT CONNECT, TEMPORARY ON DATABASE %I TO " read-only-login "', "
                                    "current_database()); "
                                    "FOR s IN SELECT nspname FROM pg_namespace "
                                    "WHERE nspname !~ '^pg_' AND nspname <> 'information_schema' LOOP "
                                    "EXECUTE format('GRANT USAGE ON SCHEMA %I TO " read-only-login "', s); "
                                    "EXECUTE format('GRANT SELECT ON ALL TABLES IN SCHEMA %I TO "
                                    read-only-login "', s); "
                                    "END LOOP; END $$")]))))

(defmethod grant-read-only-login! :sqlserver
  [driver database-id]
  (sql-jdbc.execute/do-with-connection-with-options
   driver database-id nil
   (fn [^java.sql.Connection conn]
     (next.jdbc/execute! conn [(str "IF NOT EXISTS (SELECT 1 FROM sys.server_principals "
                                    "WHERE name = N'" read-only-login "') "
                                    "CREATE LOGIN " read-only-login " WITH PASSWORD = N'" read-only-password "', "
                                    "CHECK_POLICY = OFF")])
     (next.jdbc/execute! conn [(str "ALTER LOGIN " read-only-login " WITH PASSWORD = N'" read-only-password "', "
                                    "CHECK_POLICY = OFF")])
     (next.jdbc/execute! conn [(str "IF NOT EXISTS (SELECT 1 FROM sys.database_principals "
                                    "WHERE name = N'" read-only-login "') "
                                    "CREATE USER " read-only-login " FOR LOGIN " read-only-login)])
     (next.jdbc/execute! conn [(str "ALTER ROLE db_datareader ADD MEMBER " read-only-login)]))))

(defn writable-copy
  "`details` as the details of a stored writable connection, which holds the marker `:write-data-connection`, with one
  detail added that no driver uses, so that the writable connection differs from a default connection with `details`."
  [details]
  (assoc details :write-data-connection true :data-test-writable-copy true))

(defn do-with-writable-connection!
  "Call `thunk` with a writable connection configured on the Database with `database-id` (by default the test
  database), with the [[writable-copy]] of its default connection's details, and the `:writable-connection` feature
  beside the features in force. On a driver with a [[grant-read-only-login!]] method, the default connection then logs
  in as [[read-only-login]]. A `with-premium-features` inside `thunk` that leaves the feature out takes the writable
  connection away again. Inside another call for the same Database, only adds the feature."
  ([thunk]
   (do-with-writable-connection! (mt/id) thunk))
  ([database-id thunk]
   (let [{:keys [engine details write_data_details]}
         (t2/select-one [:model/Database :engine :details :write_data_details] :id database-id)
         driver     (keyword engine)
         read-only? (contains? (methods grant-read-only-login!) driver)]
     (mt/with-additional-premium-features #{:writable-connection}
       (if (:data-test-writable-copy write_data_details)
         (thunk)
         (do
           (when read-only?
             (grant-read-only-login! driver database-id))
           (mt/with-temp-vals-in-db :model/Database database-id
                                    (cond-> {:write_data_details (writable-copy details)}
                                      read-only? (assoc :details (assoc details
                                                                        :user     read-only-login
                                                                        :password read-only-password)))
             (thunk))))))))

(defn run-as-admin!
  "Runs `saved-test` of `subject`, a subject of `subject-type`, as an admin, with a writable connection on the test
  database. A run checks whether the current user's connection is impersonated, so it needs a current user, as every
  API call has."
  [subject-type subject saved-test]
  (mt/with-test-user :crowberto
    (do-with-writable-connection!
     #(data-testing.runner/run-test! subject-type subject saved-test))))

(defn validate-test!
  "[[data-testing.runner/validate-test]], with a writable connection on the test database."
  [subject-type subject definition]
  (do-with-writable-connection!
   #(data-testing.runner/validate-test subject-type subject definition)))

(defn run-card-test!
  "Save `card`, a map of Card columns, and a CardTest of it with `inputs` and `expectations`, and run the test, started
  by crowberto."
  [card inputs expectations]
  (mt/with-temp [:model/Card     {card-id :id} card
                 :model/CardTest {test-id :id} {:card_id      card-id
                                                :inputs       inputs
                                                :expectations expectations}]
    (run-as-admin! :card
                   (t2/select-one :model/Card :id card-id)
                   (t2/select-one :model/CardTest :id test-id))))

(defmacro with-test-features
  "Body with exactly `features` and `:writable-connection` licensed, and a writable connection configured on the test
  database of the current driver, as [[do-with-writable-connection!]] configures one."
  {:style/indent 1}
  [features & body]
  `(mt/with-premium-features (conj (set ~features) :writable-connection)
     (do-with-writable-connection! (fn [] ~@body))))

(defmacro with-actions-test-data-and-a-writable-connection
  "[[mt/with-actions-test-data-and-actions-enabled]], with a writable connection on that test data's database, as
  [[do-with-writable-connection!]] configures one."
  {:style/indent 0}
  [& body]
  `(mt/with-actions-test-data-and-actions-enabled
     (do-with-writable-connection! (fn [] ~@body))))

(defn- list-endpoint
  [test-type]
  (case test-type
    :card    ["ee/card-test" :card-id]
    :segment ["ee/segment-test" :segment-id]
    :measure ["ee/measure-test" :measure-id]))

(defn can-run-flags
  "The `can_run` that `user` gets for the test with `test-id`, a `test-type` test of the subject with `subject-id`:
  under `:get` from the endpoint of the test, and under `:list` from the list of the subject's tests."
  [test-type user subject-id test-id]
  (let [[path subject-param] (list-endpoint test-type)]
    {:get  (:can_run (mt/user-http-request user :get 200 (str path "/" test-id)))
     :list (:can_run (m/find-first #(= test-id (:id %))
                                   (mt/user-http-request user :get 200 path
                                                         subject-param subject-id
                                                         :include-archived true)))}))

(defn check-list-statements-do-not-grow!
  [test-type one-test-subject-id three-tests-subject-id]
  (let [[path subject-param] (list-endpoint test-type)]
    (mt/with-data-analyst-role! (mt/user->id :lucky)
      (doseq [user [:crowberto :lucky]]
        (testing user
          (let [calls (fn [subject-id]
                        (t2/with-call-count [call-count]
                          (let [listed (mt/user-http-request user :get 200 path subject-param subject-id)]
                            {:can-run (map :can_run listed)
                             :calls   (call-count)})))]
            (calls one-test-subject-id)
            (let [one   (calls one-test-subject-id)
                  three (calls three-tests-subject-id)]
              (testing "premise: the lists hold one and three tests, each naming a fixture and each with can_run"
                (is (= [true] (:can-run one)))
                (is (= [true true true] (:can-run three))))
              (testing (str "GET /api/" path " of a subject with three tests sends as many statements as of a "
                            "subject with one")
                (is (= (:calls one) (:calls three)))))))))))

(defn subjects-on!
  "Creates, on the Database `db-id`, a Table and one subject of each kind a saved test can have, and returns their ids
  by kind: a model card, and a card, a transform, a segment and a measure on the Table, a query action, and an implicit
  action of the Table."
  [db-id]
  (let [table-id (t2/insert-returning-pk! :model/Table {:db_id db-id :schema "PUBLIC" :name "ORDERS" :active true})
        mp       (lib-be/application-database-metadata-provider db-id)
        native   (lib/native-query mp "SELECT * FROM ORDERS")
        card!    #(t2/insert-returning-pk! :model/Card (merge (mt/with-temp-defaults :model/Card)
                                                              {:database_id db-id :dataset_query native}
                                                              %))
        action!  #(t2/insert-returning-pk! :model/Action (merge {:name                   "action"
                                                                 :parameters             []
                                                                 :visualization_settings {}}
                                                                %))
        model-id (card! {:type :model})
        query    (action! {:type :query})
        by-table (action! {:type :implicit})]
    (t2/insert! :model/QueryAction {:action_id     query
                                    :database_id   db-id
                                    :dataset_query (lib/native-query mp "UPDATE ORDERS SET ID = 1")})
    (t2/insert! :model/ImplicitAction {:action_id by-table :kind "row/create" :table_id table-id})
    {:model        model-id
     :card         (card! {})
     :transform    (t2/insert-returning-pk! :model/Transform
                                            {:name   "on the database"
                                             :source {:type :query :query (lib/native-query mp "SELECT * FROM ORDERS")}
                                             :target {:type "table" :schema "PUBLIC" :name "out" :database db-id}})
     :segment      (t2/insert-returning-pk! :model/Segment
                                            {:name       "on the database"
                                             :creator_id (mt/user->id :crowberto)
                                             :definition (lib/filter (lib/query mp (lib.metadata/table mp table-id))
                                                                     (lib/= 1 1))})
     :measure      (t2/insert-returning-pk! :model/Measure
                                            (assoc (measure-on table-id "on the database")
                                                   :creator_id (mt/user->id :crowberto)))
     :query-action query
     :table-action by-table}))

(defmacro with-subject-cleanup
  "Runs `body`, then deletes the subjects that [[subjects-on!]] created, their Tables and saved tests, and the Databases
  created meanwhile."
  [& body]
  `(mt/with-model-cleanup [:model/CardTest :model/TransformTest :model/SegmentTest :model/MeasureTest :model/ActionTest
                           :model/DependencyStatus :model/Dependency :model/QueryAction :model/ImplicitAction
                           :model/Action :model/Segment :model/Measure :model/Transform :model/Card :model/Table
                           :model/Database]
     ~@body))
