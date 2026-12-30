(ns metabase-enterprise.table-remapping.sql-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.table-remapping.sql :as table-remapping.sql]
   [metabase-enterprise.workspaces.test-util :as workspaces.tu]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.test :as mt]))

(defn- rewritten
  "`sql` on `database`, rewritten with `remappings`, a `{from-spec to-spec}` map."
  [{:keys [engine] :as database} remappings sql]
  (table-remapping.sql/rewrite-sql engine sql (table-remapping.sql/table-replacements engine database remappings)))

(deftest a-table-of-another-database-does-not-make-a-name-without-a-schema-known-test
  (mt/with-temp [:model/Database database {:engine :postgres :default_schema "public"}
                 :model/Database other    {:engine :postgres :default_schema "public"}
                 :model/Table    _        {:db_id (:id other) :schema "public" :name "tickets" :active true}]
    (let [remappings {{:schema "sales" :table "tickets"} {:schema "ws" :table "sales__tickets"}}]
      (testing "an active Table of that name in the default schema of another Database does not count"
        (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo #"tickets without its schema"
                                      (rewritten database remappings "SELECT * FROM tickets")))]
          (is (= qp.error-type/invalid-query (:type (ex-data e))))))
      (testing "in the Database that has the Table, the name is that Table, and the SQL is left as it is"
        (is (= "SELECT * FROM tickets" (rewritten other remappings "SELECT * FROM tickets")))))))

(deftest a-remapped-table-of-the-default-schema-in-another-case-is-refused-without-its-schema-test
  (mt/with-temp [:model/Database database {:engine :postgres :default_schema "public"}
                 :model/Table    _        {:db_id (:id database) :schema "public" :name "tickets" :active true}]
    (testing "the known Table public.tickets may be the remapped PUBLIC.tickets"
      (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo #"tickets without its schema"
                                    (rewritten database
                                               {{:schema "PUBLIC" :table "tickets"} {:schema "ws" :table "tickets"}}
                                               "SELECT * FROM tickets")))]
        (is (= qp.error-type/invalid-query (:type (ex-data e))))))
    (testing "a remapped table of a schema with another name is not the known Table"
      (is (= "SELECT * FROM tickets"
             (rewritten database
                        {{:schema "sales" :table "tickets"} {:schema "ws" :table "tickets"}}
                        "SELECT * FROM tickets"))))))

(deftest ^:parallel a-name-without-a-database-is-not-a-remapped-table-of-another-database-test
  (let [database   {:engine :mysql :details {:db "shop"}}
        remappings {{:db "other" :schema "" :table "tasks"} {:db "ws" :schema "" :table "tasks"}}]
    (testing "the name is a table of the connected database, which is not remapped"
      (is (= "SELECT * FROM tasks" (rewritten database remappings "SELECT * FROM tasks"))))
    (testing "with its database in front, the remapped table is replaced"
      (is (= "SELECT * FROM `ws`.`tasks`" (rewritten database remappings "SELECT * FROM other.tasks"))))))

(deftest sql-that-cannot-be-parsed-is-refused-as-a-query-processor-error-test
  (mt/with-temp [:model/Database database {:engine :postgres :default_schema "public"}]
    (let [remappings {{:schema "public" :table "tickets"} {:schema "ws" :table "tickets"}}]
      (testing "SQL that parses is rewritten"
        (is (= "SELECT * FROM \"ws\".\"tickets\"" (rewritten database remappings "SELECT * FROM public.tickets"))))
      (testing "SQL that does not parse throws with the type :qp, and not as an invalid query"
        (let [sql "SELECT FROM WHERE (("
              e   (is (thrown-with-msg? clojure.lang.ExceptionInfo #"syntax errors"
                                        (rewritten database remappings sql)))]
          (is (= {:type qp.error-type/qp :sql sql :driver :postgres} (ex-data e))))))))

(deftest a-name-without-a-schema-is-the-remapped-table-of-the-default-schema-test
  (mt/with-temp [:model/Database database {:engine :postgres :default_schema "public"}]
    (let [public [{:schema "public" :table "tickets"} {:schema "ws" :table "public__tickets"}]
          sales  [{:schema "sales" :table "tickets"} {:schema "ws" :table "sales__tickets"}]]
      (doseq [remappings [[public sales] [sales public]]]
        (testing (str "remappings in the order " (mapv first remappings))
          (is (= "SELECT * FROM \"ws\".\"public__tickets\""
                 (rewritten database (into (array-map) remappings) "SELECT * FROM tickets"))))))))

(deftest a-remapped-table-with-an-empty-schema-is-replaced-where-the-sql-has-no-schema-test
  (mt/with-temp [:model/Database database {:engine :postgres :default_schema "public"}]
    (is (= "SELECT * FROM \"ws\".\"tickets\""
           (rewritten database
                      {{:schema "" :table "tickets"} {:schema "ws" :table "tickets"}}
                      "SELECT * FROM tickets")))))

(deftest the-error-for-a-name-without-a-schema-lists-every-remapped-table-of-that-name-test
  (testing "tables of two schemas"
    (mt/with-temp [:model/Database database {:engine :postgres :default_schema "public"}]
      (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo #"archive\.tickets, sales\.tickets"
                                    (rewritten database
                                               {{:schema "sales" :table "tickets"}   {:schema "ws" :table "a"}
                                                {:schema "archive" :table "tickets"} {:schema "ws" :table "b"}}
                                               "SELECT * FROM tickets")))]
        (testing "and says what to do"
          (is (re-find #"Add the schema" (ex-message e)))))))
  (testing "tables whose names differ only in case"
    (mt/with-temp [:model/Database database {:engine :h2 :default_schema "PUBLIC"}]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"PUBLIC\.Tickets, PUBLIC\.tickets"
                            (rewritten database
                                       {{:schema "PUBLIC" :table "tickets"} {:schema "ws" :table "a"}
                                        {:schema "PUBLIC" :table "Tickets"} {:schema "ws" :table "b"}}
                                       "SELECT * FROM tickets"))))))

(deftest an-unquoted-name-is-taken-as-written-on-clickhouse-test
  (when (workspaces.tu/driver-loadable? :clickhouse)
    (mt/with-temp [:model/Database database {:engine         :clickhouse
                                             :details        {:dbname "appdata"}
                                             :default_schema "appdata"}]
      (let [remappings {{:schema "appdata" :table "Orders"} {:schema "ws" :table "Orders"}}]
        (testing "Orders without quotes is the remapped Orders"
          (is (= "SELECT * FROM \"ws\".\"Orders\""
                 (rewritten database remappings "SELECT * FROM Orders")
                 (rewritten database remappings "SELECT * FROM appdata.Orders"))))
        (testing "orders is another table"
          (is (= "SELECT * FROM orders" (rewritten database remappings "SELECT * FROM orders"))))))))
