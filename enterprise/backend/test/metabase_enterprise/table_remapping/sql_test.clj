(ns metabase-enterprise.table-remapping.sql-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.table-remapping.sql :as table-remapping.sql]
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

(deftest a-name-without-a-database-is-not-a-remapped-table-of-another-database-test
  (mt/with-temp [:model/Database database {:engine :mysql :details {:db "shop"}}]
    (let [remappings {{:db "other" :schema "" :table "tasks"} {:db "ws" :schema "" :table "tasks"}}]
      (testing "the name is a table of the connected database, which is not remapped"
        (is (= "SELECT * FROM tasks" (rewritten database remappings "SELECT * FROM tasks"))))
      (testing "with its database in front, the remapped table is replaced"
        (is (= "SELECT * FROM `ws`.`tasks`" (rewritten database remappings "SELECT * FROM other.tasks")))))))

(deftest sql-that-cannot-be-parsed-is-refused-as-a-query-processor-error-test
  (mt/with-temp [:model/Database database {:engine :postgres :default_schema "public"}]
    (let [remappings {{:schema "public" :table "tickets"} {:schema "ws" :table "tickets"}}]
      (testing "SQL that parses is rewritten"
        (is (= "SELECT * FROM \"ws\".\"tickets\"" (rewritten database remappings "SELECT * FROM public.tickets"))))
      (testing "SQL that does not parse throws with the type :qp, and not as an invalid query"
        (let [sql "SELECT FROM WHERE (("
              e   (is (thrown? clojure.lang.ExceptionInfo (rewritten database remappings sql)))]
          (is (= {:type qp.error-type/qp :sql sql :driver :postgres} (ex-data e))))))))
