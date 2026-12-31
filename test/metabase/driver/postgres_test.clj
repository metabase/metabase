(ns metabase.driver.postgres-test
  "Tests for features/capabilities specific to PostgreSQL driver, such as support for Postgres UUID or enum types."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase.driver.postgres-test]}
                                                            metabase.test.data/query          {:namespaces [metabase.driver.postgres-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.driver.postgres-test]}}}}}}
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [honey.sql :as sql]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.actions.error :as actions.error]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.postgres :as postgres]
   [metabase.driver.postgres.actions :as postgres.actions]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc.actions :as sql-jdbc.actions]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.query-processor-test-util :as sql.qp-test-util]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.preprocess :as qp.preprocess]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.timezone :as qp.timezone]
   [metabase.secrets.models.secret :as secret]
   [metabase.sync.util :as sync-util]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.util :as u]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.warehouses.provider-detection :as provider-detection]
   [taoensso.nippy :as nippy])
  (:import
   (org.postgresql.util PGobject)))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [thunk]
                      ;; 1. If sync fails when loading a test dataset, don't swallow the error; throw an Exception so we
                      ;;    can debug it. This is much less confusing when trying to fix broken tests.
                      ;;
                      ;; 2. Make sure we're in Honey SQL 2 mode for all the little SQL snippets we're compiling in these
                      ;;    tests.
                      (binding [sync-util/*log-exceptions-and-continue?* false]
                        (mt/with-test-user :rasta (thunk)))))

(deftest ^:parallel extract-test
  (is (= ["extract(month from NOW())"]
         (sql.qp/format-honeysql :postgres (#'postgres/extract :month :%now)))))

(deftest ^:parallel hour-bucketing-time-without-database-type-test
  (testing (str "Hour bucketing on a TIME-typed expression without `:database-type` (as happens for "
                "fields referenced by name from a source query, #75193) should use the time-aware path "
                "and not cast to `timestamp`")
    (let [expr (h2x/with-type-info :test_col {:effective-type :type/Time})]
      (is (= ["MAKE_TIME(extract(hour from \"test_col\")::integer, 0, 0.0)"]
             (sql.qp/format-honeysql :postgres (sql.qp/date :postgres :hour expr)))))))

(deftest ^:parallel datetime-diff-test
  (is (= [["CAST("
           "  extract("
           "    year"
           "    from"
           "      AGE("
           "        DATE_TRUNC('day', CAST(? AS timestamp)),"
           "        DATE_TRUNC('day', CAST(? AS timestamp))"
           "      )"
           "  ) AS integer"
           ")"]
          "2021-10-03T09:00:00"
          "2021-10-03T09:00:00"]
         (as-> [:datetime-diff {} "2021-10-03T09:00:00" "2021-10-03T09:00:00" :year] <>
           (sql.qp/->honeysql :postgres <>)
           (sql.qp/format-honeysql :postgres <>)
           (update (vec <>) 0 #(str/split-lines (driver/prettify-native-form :postgres %)))))))

;;; ----------------------------------------------- Connection Details -----------------------------------------------

(deftest ^:parallel connection-details->spec-test
  (testing (str "Check that SSL params get added the connection details in the way we'd like # no SSL -- this should "
                "*not* include the key :ssl (regardless of its value) since that will cause the PG driver to use SSL "
                "anyway")
    (is (= {:classname                     "org.postgresql.Driver"
            :subprotocol                   "postgresql"
            :subname                       "//localhost:5432/bird_sightings"
            :OpenSourceSubProtocolOverride true
            :user                          "camsaul"
            :sslmode                       "disable"
            :ApplicationName               config/mb-version-and-process-identifier}
           (sql-jdbc.conn/connection-details->spec :postgres
                                                   {:ssl    false
                                                    :host   "localhost"
                                                    :port   5432
                                                    :dbname "bird_sightings"
                                                    :user   "camsaul"})))))

(deftest ^:parallel connection-details->spec-test-2
  (testing "ssl - check that expected params get added"
    (is (= {:classname                     "org.postgresql.Driver"
            :subprotocol                   "postgresql"
            :subname                       "//localhost:5432/bird_sightings"
            :OpenSourceSubProtocolOverride true
            :user                          "camsaul"
            :ssl                           true
            :sslmode                       "require"
            :sslpassword                   ""
            :ApplicationName               config/mb-version-and-process-identifier}
           (sql-jdbc.conn/connection-details->spec :postgres
                                                   {:ssl    true
                                                    :host   "localhost"
                                                    :port   5432
                                                    :dbname "bird_sightings"
                                                    :user   "camsaul"})))))

(deftest ^:parallel connection-details->spec-test-3
  (testing "make sure connection details w/ extra params work as expected"
    (is (= {:classname                     "org.postgresql.Driver"
            :subprotocol                   "postgresql"
            :subname                       "//localhost:5432/cool?prepareThreshold=0"
            :OpenSourceSubProtocolOverride true
            :sslmode                       "disable"
            :ApplicationName               config/mb-version-and-process-identifier}
           (sql-jdbc.conn/connection-details->spec :postgres
                                                   {:host               "localhost"
                                                    :port               "5432"
                                                    :dbname             "cool"
                                                    :additional-options "prepareThreshold=0"})))))

(deftest ^:parallel connection-details->spec-test-4
  (testing "user-specified SSL options should always take precendence over defaults"
    (is (= {:classname                     "org.postgresql.Driver"
            :subprotocol                   "postgresql"
            :subname                       "//localhost:5432/bird_sightings"
            :OpenSourceSubProtocolOverride true
            :user                          "camsaul"
            :ssl                           true
            :sslmode                       "verify-ca"
            :sslcert                       "my-cert"
            :sslkey                        "my-key"
            :sslfactory                    "myfactoryoverride"
            :sslrootcert                   "myrootcert"
            :sslpassword                   ""
            :ApplicationName               config/mb-version-and-process-identifier}
           (sql-jdbc.conn/connection-details->spec :postgres
                                                   {:ssl         true
                                                    :host        "localhost"
                                                    :port        5432
                                                    :dbname      "bird_sightings"
                                                    :user        "camsaul"
                                                    :sslmode     "verify-ca"
                                                    :sslcert     "my-cert"
                                                    :sslkey      "my-key"
                                                    :sslfactory  "myfactoryoverride"
                                                    :sslrootcert "myrootcert"})))))

(mt/defdataset duplicate-names
  [["birds"
    [{:field-name "name", :base-type :type/Text}]
    [["Rasta"]
     ["Lucky"]]]
   ["people"
    [{:field-name "name", :base-type :type/Text}
     {:field-name "bird_id", :base-type :type/Integer, :fk :birds}]
    [["Cam" 1]]]])

(deftest ^:parallel json-query-test
  (let [boop-identifier (h2x/identifier :field "boop" "bleh -> meh")]
    (testing "Transforming MBQL query with JSON in it to postgres query works"
      (let [boop-field {:nfc-path [:bleh :meh] :database-type "decimal"}]
        (is (= [::postgres/json-query
                [::h2x/identifier :field ["boop" "bleh"]]
                "decimal"
                [:meh]]
               (#'sql.qp/json-query :postgres boop-identifier boop-field)))
        (is (= ["(boop.bleh#>> (array[?]::text[]))::decimal" "meh"]
               (sql/format-expr (#'sql.qp/json-query :postgres boop-identifier boop-field))))))
    (testing "What if types are weird and we have lists"
      (let [weird-field {:nfc-path [:bleh "meh" :foobar 1234] :database-type "bigint"}]
        (is (= ["(boop.bleh#>> (array[?, ?, 1234]::text[]))::bigint" "meh" "foobar"]
               (sql/format-expr (#'sql.qp/json-query :postgres boop-identifier weird-field))))))
    (testing "Give us a boolean cast when the field is boolean"
      (let [boolean-boop-field {:database-type "boolean" :nfc-path [:bleh "boop" :foobar 1234]}]
        (is (= ["(boop.bleh#>> (array[?, ?, 1234]::text[]))::boolean" "boop" "foobar"]
               (sql/format-expr (#'sql.qp/json-query :postgres boop-identifier boolean-boop-field))))))
    (testing "Give us a bigint cast when the field is bigint (#22732)"
      (let [boolean-boop-field {:database-type "bigint" :nfc-path [:bleh "boop" :foobar 1234]}]
        (is (= ["(boop.bleh#>> (array[?, ?, 1234]::text[]))::bigint" "boop" "foobar"]
               (sql/format-expr (#'sql.qp/json-query :postgres boop-identifier boolean-boop-field))))))
    (testing "a database-type that isn't a plain type name is quoted as an identifier instead of spliced raw"
      (let [evil-field {:database-type "integer); select 1 --" :nfc-path [:bleh :meh]}]
        (is (= ["(\"boop\".\"bleh\"#>> (array[?]::text[]))::\"integer); select 1 --\"" "meh"]
               (sql.qp/format-honeysql :postgres (#'sql.qp/json-query :postgres boop-identifier evil-field))))))))

(deftest ^:parallel json-query-survives-impersonation-validation-test
  (testing "JSON-extracted field SQL still extracts the same value after `validate-impersonated-query*` re-emits it (#73776)"
    ;; `validate-impersonated-query*` runs the native SQL through sqlglot's parse-and-emit
    ;; canonicalization. We need its reconstruction of our `(parent #>> path)::field-type`
    ;; expression to keep the inner `::text[]` cast on the path argument — not on the result
    ;; of `#>>`, which would tell Postgres to read text values as array literals and fail.
    (let [parent     (h2x/identifier :field "public" "test_table" "data")
          nfc-field  {:nfc-path ["data" "key"] :database-type "text"}
          [json-sql] (sql/format-expr (#'sql.qp/json-query :postgres parent nfc-field))
          query      (lib/native-query meta/metadata-provider (str "SELECT " json-sql " AS k FROM t"))
          out-sql    (lib/raw-native-query (driver.sql/validate-impersonated-query* :postgres query))]
      ;; The broken reconstruction looks like `CAST(parent #>> array[?] AS TEXT[])` — i.e.
      ;; the cast wraps the entire `#>>` expression instead of just the path argument.
      (is (not (re-find #"(?i)#>>\s+array\s*\[\?\]\s+AS\s+TEXT\s*\[\s*\]" out-sql))
          (str "validate-impersonated-query* placed the TEXT[] cast on the result of #>> "
               "rather than on the array path argument:\n  " out-sql)))))

(deftest ^:parallel multi-stage-join-source-stage-ctes-test
  (testing "Stage CTEs of a multi-stage join source go in the top-level WITH, not inside the JOIN (#87571)"
    (let [mp       (lib.tu/mock-metadata-provider
                    (lib.tu/merged-mock-metadata-provider meta/metadata-provider {:database {:engine :postgres}})
                    {:cards [{:id            1
                              :database-id   (meta/id)
                              :dataset-query (-> (lib/query meta/metadata-provider (meta/table-metadata :checkins))
                                                 (lib/aggregate (lib/count))
                                                 (lib/breakout (meta/field-metadata :checkins :venue-id))
                                                 lib/append-stage)}]})
          card     (lib.metadata/card mp 1)
          query    (lib/query mp (lib.metadata/table mp (meta/id :venues)))
          card-col (m/find-first #(= (:name %) "VENUE_ID")
                                 (lib/join-condition-rhs-columns query card nil nil))
          query    (lib/join query (lib/join-clause card [(lib/= (lib.metadata/field mp (meta/id :venues :id))
                                                                 card-col)]))]
      (qp.store/with-metadata-provider mp
        (let [hsql        (driver/with-driver :postgres
                            (sql.qp/mbql->honeysql :postgres (qp.preprocess/preprocess query)))
              join-source (get-in hsql [:join-by 1 0 0])]
          (is (= ["__mb_stage_0" "__mb_stage_1"]
                 (map first (:with hsql))))
          (is (not (contains? join-source :with)))
          (is (=? {:from [[[::h2x/identifier :table-alias ["__mb_stage_1"]] some?]]}
                  join-source)))))))

(deftest ^:parallel single-row-aggregation-stage-cte-test
  (testing "A last stage that aggregates without breakouts goes in its own stage CTE, so Postgres can use its MIN/MAX
            index optimization, which it skips in a query level with a WITH list"
    (let [mp     (lib.tu/merged-mock-metadata-provider meta/metadata-provider {:database {:engine :postgres}})
          query  (lib/append-stage (lib/query mp (lib.metadata/table mp (meta/id :venues))))
          id-col (m/find-first #(= (:name %) "ID") (lib/visible-columns query))
          query  (lib/aggregate query (lib/max id-col))]
      (qp.store/with-metadata-provider mp
        (driver/with-driver :postgres
          (testing "without breakouts, a stage that selects the aggregation goes after it"
            (is (=? [{:source-table (meta/id :venues)}
                     {:aggregation [[:max {} [:field {} "ID"]]]}
                     {:fields [[:field {} "max"]]}]
                    (sql.qp/preprocess :postgres query))))
          (testing "with a breakout, no stage goes after the aggregation"
            (is (=? [{:source-table (meta/id :venues)}
                     {:aggregation [[:max {} [:field {} "ID"]]]
                      :breakout    [some?]}]
                    (sql.qp/preprocess :postgres (lib/breakout query (m/find-first #(= (:name %) "NAME")
                                                                                   (lib/breakoutable-columns query))))))))))))

(mt/defdataset with-uuid
  [["users"
    [{:field-name "user_id", :base-type :type/UUID}]
    [[#uuid "4f01dcfd-13f7-430c-8e6f-e505c0851027"]
     [#uuid "4652b2e7-d940-4d55-a971-7e484566663e"]
     [#uuid "da1d6ecc-e775-4008-b366-c38e7a2e8433"]
     [#uuid "7a5ce4a2-0958-46e7-9685-1a4eaa3bd08a"]
     [#uuid "84ed434e-80b4-41cf-9c88-e334427104ae"]]]])

(mt/defdataset ip-addresses
  [["addresses"
    [{:field-name "ip", :base-type {:native "inet"}, :effective-type :type/IPAddress}]
    [[[:raw "'192.168.1.1'::inet"]]
     [[:raw "'10.4.4.15'::inet"]]]]])

(defn enums-test-db-details [] (mt/dbdef->connection-details :postgres :db {:database-name "enums_test"}))

(def ^:private enums-db-sql
  (str/join
   \newline
   ["CREATE SCHEMA bird_schema;"
    "CREATE TYPE \"bird type\" AS ENUM ('toucan', 'pigeon', 'turkey');"
    "CREATE TYPE bird_status AS ENUM ('good bird', 'angry bird', 'delicious bird');"
    "CREATE TYPE bird_schema.bird_status AS ENUM ('sad bird', 'baby bird', 'big bird');"
    "CREATE TABLE birds ("
    "  name varchar PRIMARY KEY NOT NULL,"
    "  status bird_status NOT NULL,"
    "  other_status bird_schema.bird_status NOT NULL,"
    "  type \"bird type\" NOT NULL"
    ");"
    "INSERT INTO"
    "  birds (\"name\", status, other_status, \"type\")"
    "VALUES"
    "  ('Rasta', 'good bird', 'sad bird', 'toucan'),"
    "  ('Lucky', 'angry bird', 'baby bird', 'pigeon'),"
    "  ('Theodore', 'delicious bird', 'big bird', 'turkey');"]))

(defn create-enums-db!
  "Create a Postgres database called `enums_test` that has a couple of enum types and a couple columns of those types.
  One of those types has a space in the name, which is legal when quoted, to make sure we handle such wackiness
  properly."
  []
  (tx/drop-if-exists-and-create-db! driver/*driver* "enums_test")
  (let [spec (sql-jdbc.conn/connection-details->spec :postgres (enums-test-db-details))]
    (jdbc/execute! spec [enums-db-sql])))

(deftest create-schema-if-needed-nil-guard-test
  (testing "create-schema-if-needed! is a no-op when schema is nil or blank (GDGT-2144)"
    (let [executed-queries (atom [])]
      (with-redefs [driver/execute-raw-queries! (fn [_driver _conn-spec queries]
                                                  (swap! executed-queries conj queries))]
        (driver/create-schema-if-needed! :postgres ::fake-conn nil)
        (driver/create-schema-if-needed! :postgres ::fake-conn "")
        (driver/create-schema-if-needed! :postgres ::fake-conn "   ")
        (is (empty? @executed-queries)
            "nil/blank schema should not issue any SQL")))))

(deftest ^:parallel describe-fields-sql-nil-schema-test
  (testing "describe-fields-sql for Postgres handles nil schema-names correctly (GDGT-2144)"
    (let [[nil-schema-sql]   (sql-jdbc.sync/describe-fields-sql
                              :postgres
                              {:schema-names [nil]
                               :table-names  ["my_table"]
                               :details      {}})
          [mixed-schema-sql] (sql-jdbc.sync/describe-fields-sql
                              :postgres
                              {:schema-names [nil "public"]
                               :table-names  ["my_table"]
                               :details      {}})
          [normal-schema-sql] (sql-jdbc.sync/describe-fields-sql
                               :postgres
                               {:schema-names ["public"]
                                :table-names  ["my_table"]
                                :details      {}})]
      (is (not (re-find #"(?i)IN \(NULL\)" nil-schema-sql))
          "rendered SQL must not contain `IN (NULL)` which never matches anything")
      (is (re-find #"\"table_schema\" IS NULL" nil-schema-sql)
          "passing [nil] schemas should produce an IS NULL check on table_schema")
      (is (re-find #"\"table_schema\" IN .+OR .+\"table_schema\" IS NULL" mixed-schema-sql)
          "mixed nil + non-nil schemas should include both IN and IS NULL")
      (is (not (re-find #"\"table_schema\" IS NULL" normal-schema-sql))
          "non-nil-only schemas should not have IS NULL on table_schema"))))

;; API tests are in [[metabase.actions-rest.api-test]]
(deftest ^:parallel actions-maybe-parse-sql-violate-not-null-constraint-test
  (testing "violate not null constraint"
    (is (=? {:type :metabase.actions.error/violate-not-null-constraint,
             :message "Ranking must have values."
             :errors {"ranking" "You must provide a value."}}
            (sql-jdbc.actions/maybe-parse-sql-error
             :postgres actions.error/violate-not-null-constraint nil :model.row/created
             "ERROR: null value in column \"ranking\" violates not-null constraint\n  Detail: Failing row contains (3, admin, null).")))))

(deftest ^:parallel actions-maybe-parse-sql-violate-not-null-constraint-test-2
  (testing "violate not null constraint"
    (is (=? {:type :metabase.actions.error/violate-not-null-constraint,
             :message "Ranking must have values."
             :errors {"ranking" "You must provide a value."}}
            (sql-jdbc.actions/maybe-parse-sql-error
             :postgres actions.error/violate-not-null-constraint nil :model.row/created
             "ERROR: null value in column \"ranking\" of relation \"group\" violates not-null constraint\n  Detail: Failing row contains (57, admin, null).")))))

(deftest actions-maybe-parse-sql-error-violate-unique-constraint-test
  (testing "violate unique constraint"
    (mt/with-dynamic-fn-redefs [postgres.actions/constraint->column-names (constantly ["ranking"])]
      (is (=? {:type :metabase.actions.error/violate-unique-constraint,
               :message "Ranking already exists.",
               :errors {"ranking" "This Ranking value already exists."}}
              (sql-jdbc.actions/maybe-parse-sql-error
               :postgres actions.error/violate-unique-constraint nil nil
               "Batch entry 0 UPDATE \"public\".\"group\" SET \"ranking\" = CAST(2 AS INTEGER) WHERE \"public\".\"group\".\"id\" = 1 was aborted: ERROR: duplicate key value violates unique constraint \"group_ranking_key\"\n  Detail: Key (ranking)=(2) already exists.  Call getNextException to see other errors in the batch."))))))

(deftest ^:parallel actions-maybe-parse-sql-error-incorrect-type-test
  (testing "incorrect type"
    (is (=? {:type :metabase.actions.error/incorrect-value-type,
             :message "Some of your values aren’t of the correct type for the database.",
             :errors {}}
            (sql-jdbc.actions/maybe-parse-sql-error
             :postgres actions.error/incorrect-value-type nil nil
             "Batch entry 0 UPDATE \"public\".\"group\" SET \"ranking\" = CAST('S' AS INTEGER) WHERE \"public\".\"group\".\"id\" = 1 was aborted: ERROR: invalid input syntax for type integer: \"S\"  Call getNextException to see other errors in the batch.")))))

(deftest ^:parallel actions-maybe-parse-sql-error-violate-fk-constraints-test
  (testing "violate fk constraints"
    (is (=? {:type    :metabase.actions.error/violate-foreign-key-constraint,
             :message "Unable to create a new record."
             :errors  {"group-id" "This value does not exist in table \"group\"."}}
            (sql-jdbc.actions/maybe-parse-sql-error
             :postgres actions.error/violate-foreign-key-constraint nil :model.row/create
             "ERROR: insert or update on table \"user\" violates foreign key constraint \"user_group-id_group_-159406530\"\n  Detail: Key (group-id)=(999) is not present in table \"group\".")))))

(deftest ^:parallel actions-maybe-parse-sql-error-violate-fk-constraints-test-2
  (testing "violate fk constraints"
    (is (=? {:type    :metabase.actions.error/violate-foreign-key-constraint,
             :message "Other rows refer to this value so it cannot be changed."
             :errors  {"id" "Referenced in table \"user\"."}}
            (sql-jdbc.actions/maybe-parse-sql-error
             :postgres actions.error/violate-foreign-key-constraint nil :model.row/update
             "ERROR: update or delete on table \"group\" violates foreign key constraint \"user_group-id_group_-159406530\" on table \"user\"\n  Detail: Key (id)=(1) is still referenced from table \"user\".")))))

(deftest ^:parallel actions-maybe-parse-sql-error-violate-fk-constraints-test-3
  (testing "violate fk constraints"
    (is (=? {:type :metabase.actions.error/violate-foreign-key-constraint,
             :message "Other rows refer to this row so it cannot be deleted.",
             :errors {}}
            (sql-jdbc.actions/maybe-parse-sql-error
             :postgres actions.error/violate-foreign-key-constraint nil :model.row/delete
             "ERROR: update or delete on table \"group\" violates foreign key constraint \"user_group-id_group_-159406530\" on table \"user\"\n  Detail: Key (id)=(1) is still referenced from table \"user\".")))))

(deftest can-set-ssl-key-via-gui
  (testing "ssl key can be set via the gui (#20319)"
    (mt/with-dynamic-fn-redefs [secret/value-as-file!
                                (fn [driver details secret-property & [_ext]]
                                  (str "file:" secret-property "="  (u/bytes-to-string (:value (#'secret/resolve-secret-map driver details secret-property)))))]
      (is (= "file:ssl-key=/clientkey.pkcs12"
             (:sslkey
              (#'postgres/ssl-params
               {:ssl true
                :ssl-client-cert-options "local"
                :ssl-client-cert-path "/client.pem"
                :ssl-key-options "local"
                :ssl-key-password-value "sslclientkeypw!"
                :ssl-key-path "/clientkey.pkcs12" ;; <-- this is what is set via ui.
                :ssl-mode "verify-ca"
                :ssl-root-cert-options "local"
                :ssl-root-cert-path "/root.pem"
                :ssl-use-client-auth true
                :tunnel-enabled false
                :advanced-options false
                :dbname "metabase"
                :engine :postgres
                :host "localhost"
                :user "bcm"
                :password "abcdef123"
                :port 5432})))))))

(deftest pkcs-12-extension-test
  (testing "Uploaded PKCS-12 SSL keys are stored in a file with the .p12 extension (#20319)"
    (letfn [(absolute-path [^java.io.File file]
              (some-> file .getAbsolutePath))]
      (is (-> (#'postgres/ssl-params
               {:ssl                 true
                :ssl-key-options     "uploaded"
                :ssl-key-value       "data:application/x-pkcs12;base64,SGVsbG8="
                :ssl-mode            "require"
                :ssl-use-client-auth true
                :tunnel-enabled      false
                :advanced-options    false
                :dbname              "metabase"
                :engine              :postgres
                :host                "localhost"
                :user                "bcm"
                :password            "abcdef123"
                :port                5432})
              :sslkey
              absolute-path
              (str/ends-with? ".p12"))))))

(deftest ^:parallel detect-provider-from-database-test
  (let [tests [["Aiven" "mydb-project.aivencloud.com"]
               ["Amazon RDS" "czrs8kj4isg7.us-east-1.rds.amazonaws.com"]
               ["Azure" "production-flexible-server.postgres.database.azure.com"]
               ["Crunchy Data" "p.vbjrfujv5beutaoelw725gvi3i.db.postgresbridge.com"]
               ["DigitalOcean" "cluster-do-user-1234567-0.db.ondigitalocean.com"]
               ["Fly.io" "db.fly.dev"]
               ["Neon" "ep-autumn-frost-alwlmval-pooler.ap-southeast-1.aws.neon.tech"]
               ["PlanetScale" "my-db.horizon.psdb.cloud"]
               ["Railway" "nodejs-copy-production-7aa4.up.railway.app"]
               ["Render" "your_host_name.your_region-postgres.render.com"]
               ["Scaleway" "my-db.region-1.scw.cloud"]
               ["Supabase" "db.apbkobhfnmcqqzqeeqss.supabase.co"]
               ["Supabase" "aws-0-us-west-1.pooler.supabase.com"]
               ["Timescale" "service.project.tsdb.cloud.timescale.com"]]]
    (testing "full database entity detection with postgres engine"
      (doseq [[provider host] tests]
        (let [database {:details {:host host} :engine :postgres}]
          (is (= provider (provider-detection/detect-provider-from-database database))))))))

(defn pg-obj [type val]
  (doto (PGobject.) (.setType type) (.setValue val)))

(deftest pgobject-freeze-thaw-test
  (letfn [(test-pgobject-caching [obj]
            (is (= obj (-> obj nippy/freeze nippy/thaw))))]
    (testing "Simple PGobject instances can be frozen and thawed"
      (test-pgobject-caching (pg-obj "foo_type" "abc_val")))
    (testing "PGobjects in an array can be frozen and thawed"
      (let [pg-obj-1 (pg-obj "foo_type" "abc_val")
            pg-obj-2 (pg-obj "foo_type" "xyz_val")
            pg-obj-arr [pg-obj-1 pg-obj-2]]
        (test-pgobject-caching pg-obj-arr)))
    (testing "PGobjects in a map can be frozen and thawed"
      (let [pg-object (pg-obj "foo_type" "abc_val")
            pg-obj-map {:data [pg-object] :metadata {:type "test"}}]
        (test-pgobject-caching pg-obj-map)))))

(deftest ^:parallel url-building-details-reject-separators-test
  (doseq [details [{:host "localhost" :port 5432 :user "u" :db "a?b"}
                   {:host "localhost:5432/d?b" :port 5432 :user "u" :db "d"}]]
    (testing (pr-str details)
      (is (=? {:status-code 400}
              (try (driver.u/validate-connection-parameters! :postgres details)
                   nil
                   (catch clojure.lang.ExceptionInfo e
                     (ex-data e))))))))

(deftest ^:parallel discrete-percentile-test
  (testing ":percentile-type :discrete compiles to PERCENTILE_DISC; the default stays PERCENTILE_CONT"
    (sql.qp-test-util/test-percentile-sql {:engine :postgres} sql.qp-test-util/standard-percentile-sql)))

(deftest pinned-current-datetime-is-an-instant-literal-test
  (testing "while the clock is pinned, the current time is a literal of the pinned instant, with its offset"
    (mt/with-results-timezone-id "Asia/Tokyo"
      (driver/with-driver :postgres
        (let [form (qp.timezone/with-pinned-now (t/instant "2020-06-17T12:00:00Z")
                     (sql.qp/current-datetime-honeysql-form :postgres))]
          (is (= ["timestamp with time zone '2020-06-17 21:00:00.000 +09:00'"]
                 (sql.qp/format-honeysql :postgres form)))
          (is (= "timestamptz" (h2x/database-type form))))))))

(deftest ^:parallel table-sample-split-stage-compile-test
  (let [mp     (lib.tu/merged-mock-metadata-provider meta/metadata-provider {:database {:engine :postgres}})
        stages (fn [nest query]
                 (mapv :table-sample (:stages (nest (qp.preprocess/preprocess query)))))]
    (driver/with-driver :postgres
      (qp.store/with-metadata-provider mp
        (testing "a breakout on an expression splits the stage; the sample stays with the source table"
          (let [query (as-> (lib/query mp (meta/table-metadata :venues)) $
                        (lib/expression $ "price2" (lib/+ (meta/field-metadata :venues :price) 1))
                        (lib/breakout $ (lib/expression-ref $ "price2"))
                        (lib/aggregate $ (lib/count))
                        (lib/with-table-sample $ {:percent 2.5}))
                sql   (:query (qp.compile/compile query))]
            (is (= [{:percent 2.5} nil] (stages driver-api/nest-expressions query)))
            (is (re-find #"\(SELECT .* FROM \"PUBLIC\"\.\"VENUES\" TABLESAMPLE SYSTEM \(2\.5\)\)" sql))
            (is (= 1 (count (re-seq #"TABLESAMPLE" sql))))))
        (testing "a cumulative aggregation with a breakout splits the stage; the sample stays with the source table"
          (let [query (-> (lib/query mp (meta/table-metadata :checkins))
                          (lib/breakout (lib/with-temporal-bucket (meta/field-metadata :checkins :date) :month))
                          (lib/aggregate (lib/cum-count))
                          (lib/with-table-sample {:percent 2.5}))
                sql   (:query (qp.compile/compile query))]
            (is (= [{:percent 2.5} nil]
                   (stages driver-api/nest-breakouts-in-stages-with-window-aggregation query)))
            (is (re-find #"\(SELECT .* FROM \"PUBLIC\"\.\"CHECKINS\" TABLESAMPLE SYSTEM \(2\.5\)\)" sql))
            (is (= 1 (count (re-seq #"TABLESAMPLE" sql))))))))))

(deftest ^:parallel enum-expression-and-aggregation-filter-test
  (testing "Filtering on Postgres enum custom columns and aggregations casts literals to the enum type (#90764)"
    (let [base-mp  (lib.tu/mock-metadata-provider
                    meta/metadata-provider
                    {:database (assoc meta/database :engine :postgres)
                     :fields   [(assoc (meta/field-metadata :products :category)
                                       :base-type      :type/PostgresEnum
                                       :effective-type :type/PostgresEnum
                                       :database-type  "product_category")
                                (assoc (meta/field-metadata :products :vendor)
                                       :base-type      :type/PostgresEnum
                                       :effective-type :type/PostgresEnum
                                       :database-type  "\"custom_schema\".\"product_vendor\"")]})
          products (lib/query base-mp (lib.metadata/table base-mp (meta/id :products)))
          category (lib.metadata/field base-mp (meta/id :products :category))
          vendor   (lib.metadata/field base-mp (meta/id :products :vendor))
          rating   (lib.metadata/field base-mp (meta/id :products :rating))
          col      (fn [query column-name]
                     (m/find-first #(= (:name %) column-name) (lib/filterable-columns query)))
          where    (fn [query]
                     (let [sql (str/replace (:query (qp.compile/compile query)) #"\s+" " ")]
                       (subs sql (.indexOf ^String sql "WHERE"))))]
      (testing "custom column referencing an enum column in the same stage"
        (let [with-copy (lib/expression products "Category copy" category)]
          (is (= "WHERE \"PUBLIC\".\"PRODUCTS\".\"CATEGORY\" = CAST(? AS \"product_category\") LIMIT 1048575"
                 (where (lib/filter with-copy (lib/= (col with-copy "Category copy") "Widget")))))
          (is (= "WHERE (\"PUBLIC\".\"PRODUCTS\".\"CATEGORY\" <> CAST(? AS \"product_category\")) OR (\"PUBLIC\".\"PRODUCTS\".\"CATEGORY\" IS NULL) LIMIT 1048575"
                 (where (lib/filter with-copy (lib/!= (col with-copy "Category copy") "Widget")))))
          (is (= "WHERE \"PUBLIC\".\"PRODUCTS\".\"CATEGORY\" > CAST(? AS \"product_category\") LIMIT 1048575"
                 (where (lib/filter with-copy (lib/> (col with-copy "Category copy") "Widget")))))
          (is (= "WHERE \"PUBLIC\".\"PRODUCTS\".\"CATEGORY\" BETWEEN CAST(? AS \"product_category\") AND CAST(? AS \"product_category\") LIMIT 1048575"
                 (where (lib/filter with-copy (lib/between (col with-copy "Category copy") "Doohickey" "Widget")))))
          (is (= "WHERE (\"PUBLIC\".\"PRODUCTS\".\"CATEGORY\" = CAST(? AS \"product_category\")) OR (\"PUBLIC\".\"PRODUCTS\".\"CATEGORY\" = CAST(? AS \"product_category\")) LIMIT 1048575"
                 (where (lib/filter with-copy (lib/= (col with-copy "Category copy") "Doohickey" "Widget")))))))
      (testing "custom column referencing an enum column filtered in the next stage"
        (let [q (as-> (lib/expression products "Category copy" category) q
                  (lib/append-stage q)
                  (lib/filter q (lib/= (col q "Category copy") "Widget")))]
          (is (= "WHERE \"__mb_source\".\"Category copy\" = CAST(? AS \"product_category\") LIMIT 1048575"
                 (where q)))))
      (testing "case and coalesce expressions over an enum column"
        (let [case-q     (as-> (lib/expression products "Case cat" (lib/case [[(lib/> rating 3) category]] category)) q
                           (lib/filter q (lib/= (col q "Case cat") "Widget")))
              coalesce-q (lib/filter products (lib/= (lib/coalesce category category) "Widget"))]
          (is (str/includes? (where case-q) "= CAST(? AS \"product_category\")"))
          (is (= "WHERE COALESCE(\"PUBLIC\".\"PRODUCTS\".\"CATEGORY\", \"PUBLIC\".\"PRODUCTS\".\"CATEGORY\") = CAST(? AS \"product_category\") LIMIT 1048575"
                 (where coalesce-q)))))
      (testing "max and min aggregations over an enum column filtered in the next stage"
        (doseq [[agg-name agg-fn] [["max" lib/max] ["min" lib/min]]]
          (let [q (as-> products q
                    (lib/breakout q rating)
                    (lib/aggregate q (agg-fn category))
                    (lib/append-stage q)
                    (lib/filter q (lib/= (col q agg-name) "Widget")))]
            (is (= (format "WHERE \"__mb_source\".\"%s\" = CAST(? AS \"product_category\")" agg-name)
                   (where q))))))
      (testing "saved question with enum custom column or max aggregation filtered in an outer query"
        (let [copy-card-q (lib/expression products "Category copy" category)
              max-card-q  (-> products (lib/breakout rating) (lib/aggregate (lib/max category)))
              mp          (lib.tu/mock-metadata-provider
                           base-mp
                           {:cards [{:id 101, :name "Copy card", :database-id (meta/id), :dataset-query copy-card-q}
                                    {:id 102, :name "Max card", :database-id (meta/id), :dataset-query max-card-q}]})
              q-copy      (as-> (lib/query mp (lib.metadata/card mp 101)) q
                            (lib/filter q (lib/= (col q "Category copy") "Widget")))
              q-max       (as-> (lib/query mp (lib.metadata/card mp 102)) q
                            (lib/filter q (lib/= (col q "max") "Widget")))]
          (is (= "WHERE \"__mb_source\".\"Category copy\" = CAST(? AS \"product_category\") LIMIT 1048575"
                 (where q-copy)))
          (is (= "WHERE \"__mb_source\".\"max\" = CAST(? AS \"product_category\")"
                 (where q-max)))))
      (testing ":string/= parameter targeting an enum custom column"
        (let [with-copy (lib/expression products "Category copy" category)
              q         (assoc with-copy :parameters [{:type   :string/=
                                                       :target [:dimension [:expression "Category copy"]]
                                                       :value  ["Widget"]}])]
          (is (= "WHERE \"PUBLIC\".\"PRODUCTS\".\"CATEGORY\" = CAST(? AS \"product_category\") LIMIT 1048575"
                 (where q)))))
      (testing "schema-qualified enum type on a custom column"
        (let [with-vendor (lib/expression products "Vendor copy" vendor)]
          (is (= "WHERE \"PUBLIC\".\"PRODUCTS\".\"VENDOR\" = CAST(? AS \"custom_schema\".\"product_vendor\") LIMIT 1048575"
                 (where (lib/filter with-vendor (lib/= (col with-vendor "Vendor copy") "Acme")))))))
      (testing "missing database-type on a :type/PostgresEnum value throws a clear invalid-query error"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Cannot cast value to PostgreSQL enum without a database type"
             (sql.qp/->honeysql :postgres [:value {:base-type :type/PostgresEnum} "Widget"])))))))
