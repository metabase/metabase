(ns ^:mb/driver-tests metabase.test.data.redshift-test
  "Tests for the Redshift test extensions. None of them queries Redshift."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.test.data.redshift :as redshift.tx]
   [metabase.test.data.sql :as sql.tx])
  (:import
   (java.sql SQLException)))

(set! *warn-on-reflection* true)

(def ^:private static-dbdef
  (tx/map->DatabaseDefinition
   {:database-name     "bird-flocks-unit"
    :table-definitions [{:table-name        "bird"
                         :field-definitions []
                         :rows              [[1]]}]
    :options           {:static true}}))

(def ^:private private-dbdef
  (assoc static-dbdef
         :database-name "private-flocks-unit"
         :options {}))

(defn- forget-datasets!
  "Remove the test datasets from the record that [[redshift.tx/dataset-schema]] keeps."
  []
  (swap! @#'redshift.tx/dataset-schemas dissoc (:database-name static-dbdef) (:database-name private-dbdef)))

(deftest shared-schema-test
  (mt/test-driver :redshift
    (let [shared-schema #'redshift.tx/shared-schema
          shared        (shared-schema static-dbdef)]
      (testing "a static dataset gets one shared schema, stamped with the date and keyed by its definition"
        (is (re-matches #"sha_\d{4}_\d{2}_\d{2}_v\d+_[0-9a-f]{16}_bird_flocks_unit" shared))
        (is (= shared
               (shared-schema static-dbdef))))
      (testing "a changed definition gets a different schema"
        (is (not= shared
                  (shared-schema (assoc-in static-dbdef [:table-definitions 0 :rows] [[2]]))))))))

(deftest dataset-schema-test
  (mt/test-driver :redshift
    (try
      (let [session (redshift.tx/unique-session-schema)
            shared  (#'redshift.tx/shared-schema static-dbdef)]
        (testing "a name that no definition was seen for is in the session schema"
          (is (= session
                 (redshift.tx/dataset-schema (:database-name static-dbdef)))))
        (testing "given the definition"
          (is (= shared
                 (redshift.tx/dataset-schema static-dbdef)))
          (is (= session
                 (redshift.tx/dataset-schema private-dbdef))))
        (#'redshift.tx/remember-dataset-schema! static-dbdef)
        (#'redshift.tx/remember-dataset-schema! private-dbdef)
        (testing "given only the name, once a test extension method was handed the definition"
          (is (= shared
                 (redshift.tx/dataset-schema (:database-name static-dbdef))))
          (is (= session
                 (redshift.tx/dataset-schema (:database-name private-dbdef))))
          (is (= [shared "bird_flocks_unit_bird"]
                 (sql.tx/qualified-name-components :redshift (:database-name static-dbdef) "bird")))
          (is (= shared
                 (tx/fake-sync-schema :redshift (:database-name static-dbdef)))))
        (testing "the default dataset is found by name alone"
          (let [schema (redshift.tx/dataset-schema "test-data")]
            (is (str/starts-with? schema "sha_"))
            (is (str/ends-with? schema "_test_data")))))
      (finally
        (forget-datasets!)))))

(deftest connection-details-test
  (mt/test-driver :redshift
    (try
      (let [session (redshift.tx/unique-session-schema)]
        (testing "a static dataset's Database sees its shared schema and the session schema"
          (is (= (str "spectrum," (#'redshift.tx/shared-schema static-dbdef) "," session)
                 (:schema-filters-patterns (tx/dbdef->connection-details :redshift :db static-dbdef)))))
        (testing "any other Database sees the session schema"
          (is (= (str "spectrum," session)
                 (:schema-filters-patterns (tx/dbdef->connection-details :redshift :db private-dbdef))))
          (is (= (str "spectrum," session)
                 (:schema-filters-patterns (tx/dbdef->connection-details :redshift nil nil))))))
      (finally
        (forget-datasets!)))))

(deftest table-perms-schemas-test
  (mt/test-driver :redshift
    (testing "the schemas to grant usage on are read from the qualified table names"
      (is (= #{"sha_x" "temp_y"}
             (set (#'redshift.tx/table-perms-schemas {"\"sha_x\".\"test_data_venues\""   {}
                                                      "\"sha_x\".\"test_data_checkins\"" {}
                                                      "\"temp_y\".\"my_table\""          {}})))))))

(defn- drop-roles-with-errors! [errors-by-attempt]
  (let [connection      (Object.)
        connections     (atom 0)
        statements      (atom [])
        with-connection (fn [_ _ f]
                          (swap! connections inc)
                          (f {:connection connection}))
        execute         (fn [spec [statement] opts]
                          (is (identical? connection (:connection spec)))
                          (is (= {:transaction? false} opts))
                          (let [attempt (count (swap! statements conj statement))]
                            (when-let [error (get errors-by-attempt attempt)]
                              (throw error))))]
    (mt/with-dynamic-fn-redefs [redshift.tx/do-with-one-connection with-connection
                                redshift.tx/unique-session-schema   (constantly "session")
                                sql.tx/qualify-and-quote            (fn [_ role] (format "\"%s\"" role))
                                jdbc/execute!                       execute]
      (let [error (try
                    ((get-method tx/drop-roles! :redshift) :redshift {} {"birder" {"\"shared\".\"birds\"" {}}} nil)
                    nil
                    (catch SQLException e e))]
        (is (= 1 @connections))
        [error @statements]))))

(deftest drop-roles-conflict-test
  (let [message       "could not complete because of conflict with concurrent transaction"
        conflict      (SQLException. (str "ERROR: " message) "XX000")
        table-revoke  "REVOKE ALL PRIVILEGES ON \"shared\".\"birds\" FROM \"birder\""
        schema-revoke "REVOKE ALL PRIVILEGES ON SCHEMA \"shared\" FROM \"birder\""]
    (testing "only the failed statement is retried, then cleanup continues in order"
      (is (= [nil [table-revoke
                   schema-revoke
                   schema-revoke
                   "REVOKE ALL PRIVILEGES ON ALL TABLES IN SCHEMA \"session\" FROM \"birder\""
                   "REVOKE ALL PRIVILEGES ON SCHEMA \"session\" FROM \"birder\";"
                   "DROP USER IF EXISTS \"birder\""]]
             (drop-roles-with-errors! {2 conflict}))))
    (testing "a second conflict propagates without another retry"
      (let [first-conflict (SQLException. message "XX000")]
        (is (= [conflict [table-revoke schema-revoke schema-revoke]]
               (drop-roles-with-errors! {2 first-conflict, 3 conflict})))))
    (testing "both SQLState and message must match"
      (doseq [error [(SQLException. "other internal error" "XX000")
                     (SQLException. message "42000")]]
        (is (= [error [table-revoke schema-revoke]]
               (drop-roles-with-errors! {2 error})))))))
