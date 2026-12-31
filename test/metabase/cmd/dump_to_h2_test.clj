(ns metabase.cmd.dump-to-h2-test
  (:require
   [clojure.java.io :as io]
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer :all]
   [honey.sql :as sql]
   [metabase.app-db.connection :as mdb.connection]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.encryption :as mdb.encryption]
   [metabase.app-db.test-util :as mdb.test-util]
   [metabase.cmd.copy :as copy]
   [metabase.cmd.copy.h2 :as copy.h2]
   [metabase.cmd.core :as cmd]
   [metabase.cmd.dump-to-h2 :as dump-to-h2]
   [metabase.cmd.load-from-h2 :as load-from-h2]
   [metabase.cmd.test-util :as cmd.test-util]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.settings.core :refer [defsetting]]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.test.initialize.db :as initialize.db]
   [metabase.util.encryption-test :as encryption-test]
   [metabase.util.i18n.impl :as i18n.impl]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- setting-value-sql
  "The `[sql & params]` selecting the raw value of the setting `setting-key`, quoting the H2 keywords `VALUE` and `KEY`."
  [setting-key]
  (sql/format {:select [[[:raw "\"VALUE\""]]]
               :from   [(t2/table-name :model/Setting)]
               :where  [:= [:raw "\"KEY\""] setting-key]}
              {:quoted false}))

(defn- database-details-sql
  "The `[sql & params]` selecting the raw details of the databases matching `where`."
  [where]
  (sql/format {:select [:details]
               :from   [(t2/table-name :model/Database)]
               :where  where}
              {:quoted false}))

(defsetting dump-to-h2-test-setting
  "Test setting -- a setting row to check is dumped decrypted or encrypted as asked."
  :visibility :internal
  :encryption :when-encryption-key-set)

(deftest dump-deletes-target-db-files-tests
  ;; test fails when the application db is anything but H2 presently
  ;; TODO: make this test work with postgres / mysql / mariadb
  (mt/with-temp-file [tmp-h2-db "mbtest_dump.h2"
                      tmp-h2-db-mv "mbtest_dump.h2.mv.db"]
    (let [h2-file-dump-content "H:2,block:61,blockSize:1000,chunk:7,clean:1,created:18e17379d42,format:2,version:7"
          file-contents        {tmp-h2-db    h2-file-dump-content
                                tmp-h2-db-mv h2-file-dump-content}]
      ;; 1. Don't actually run the copy steps themselves or the flush
      (mt/with-dynamic-fn-redefs [copy/copy!    (constantly nil)
                                  jdbc/execute! (constantly nil)]
        (doseq [[filename contents] file-contents]
          (spit filename contents))
        (dump-to-h2/dump-to-h2! tmp-h2-db)
        (doseq [filename (keys file-contents)]
          (testing (str filename " was deleted")
            (is (false? (.exists (io/file filename))))))))))

(deftest cmd-dump-to-h2-returns-code-from-dump-test
  (mt/with-dynamic-fn-redefs [dump-to-h2/dump-to-h2! #(throw (Exception. "err"))
                              cmd/system-exit!       identity]
    (is (= 1 (cmd/dump-to-h2 "file1")))))

(defn persistent-data-source
  "Return a jdbc spec for the specified `db-type` on the db `db-name`. An H2 database stays for two minutes after its last
  connection closes, because a test has none open while it migrates the target of a dump."
  ^javax.sql.DataSource [db-type db-name]
  (let [spec (if (= db-type :h2)
               {:subprotocol "h2"
                :subname     (format "mem:%s;DB_CLOSE_DELAY=120" db-name)
                :classname   "org.h2.Driver"}
               (mdb/spec db-type (tx/dbdef->connection-details db-type :db {:database-name db-name})))]
    (mdb.test-util/->ClojureJDBCSpecDataSource spec)))

(deftest dump-to-h2-dump-plaintext-test
  (testing "dump-to-h2 --dump-plaintext"
    (let [h2-fixture-db-file @cmd.test-util/fixture-db-file-path
          db-name            (str "test_" (mt/random-name))]
      (mt/with-temp-file [h2-file-plaintext   (format "out-%s.db" (mt/random-name))
                          h2-file-enc         (format "out-%s.db" (mt/random-name))
                          h2-file-default-enc (format "out-%s.db" (mt/random-name))]
        (mt/test-drivers #{:h2 :postgres :mysql}
          (mt/with-dynamic-fn-redefs [i18n.impl/site-locale-from-setting (constantly nil)]
            (binding [config/*disable-setting-cache* true]
              (mdb/with-application-db (mdb.connection/application-db
                                        driver/*driver*
                                        (persistent-data-source driver/*driver* db-name))
                (when-not (= driver/*driver* :h2)
                  (tx/create-db! driver/*driver* {:database-name db-name}))
                (initialize.db/load-snapshot-if-empty!)
                (cmd.test-util/seed-h2-dump-file! h2-file-plaintext)
                (cmd.test-util/seed-h2-dump-file! h2-file-enc)
                (binding [copy/*copy-h2-database-details* true]
                  (load-from-h2/load-from-h2! h2-fixture-db-file)
                  (encryption-test/with-secret-key "89ulvIGoiYw6mNELuOoEZphQafnF/zYe+3vT+v70D1A="
                    ;; the fixture was loaded unencrypted; encrypt it under the key first (as `enable-encryption`
                    ;; does) so no encrypted column is left plaintext for the strict model reads
                    ;; the update and dump below trigger
                    (mdb.encryption/encrypt-db driver/*driver* (:data-source (mdb.connection/current-application-db)) nil)
                    (t2/insert! :model/Setting {:key "dump-to-h2-test-setting", :value "baz"})
                    (t2/update! :model/Database :id 1 {:details {:db "/tmp/test.db"}})
                    (dump-to-h2/dump-to-h2! h2-file-plaintext {:dump-plaintext? true, :keep-existing? true})
                    (dump-to-h2/dump-to-h2! h2-file-enc {:dump-plaintext? false, :keep-existing? true})
                    (dump-to-h2/dump-to-h2! h2-file-default-enc)))
                (testing "decodes settings and dashboard.details"
                  (with-open [target-conn (.getConnection (copy.h2/h2-data-source h2-file-plaintext))]
                    (is (= "baz" (:value (first (jdbc/query {:connection target-conn}
                                                            (setting-value-sql "dump-to-h2-test-setting"))))))
                    (is (= "{\"db\":\"/tmp/test.db\"}"
                           (:details (first (jdbc/query {:connection target-conn}
                                                        (database-details-sql [:= :id 1]))))))))
                (testing "when flag is set to false, encrypted settings and dashboard.details are still encrypted"
                  (with-open [target-conn (.getConnection (copy.h2/h2-data-source h2-file-enc))]
                    (is (not (= "baz"
                                (:value (first (jdbc/query {:connection target-conn}
                                                           (setting-value-sql "dump-to-h2-test-setting")))))))
                    (is (not (= "{\"db\":\"/tmp/test.db\"}"
                                (:details (first (jdbc/query {:connection target-conn}
                                                             (database-details-sql [:= :id 1])))))))))
                (testing "defaults to not decrypting"
                  (with-open [target-conn (.getConnection (copy.h2/h2-data-source h2-file-default-enc))]
                    (is (not (= "baz"
                                (:value (first (jdbc/query {:connection target-conn}
                                                           (setting-value-sql "dump-to-h2-test-setting")))))))
                    (is (not (= "{\"db\":\"/tmp/test.db\"}"
                                (:details (first (jdbc/query {:connection target-conn}
                                                             (database-details-sql [:= :id 1])))))))))))))))))

(deftest dump-to-h2-dump-is-attached-dwh-test
  (testing "dump-to-h2 --dump-plaintext with is_attached_dwh"
    (let [h2-fixture-db-file @cmd.test-util/fixture-db-file-path
          db-name            (str "test_" (mt/random-name))]
      (mt/with-temp-file [h2-file (format "out-%s.db" (mt/random-name))]
        (mt/test-drivers #{:h2 :postgres :mysql}
          (mt/with-dynamic-fn-redefs [i18n.impl/site-locale-from-setting (constantly nil)]
            (binding [config/*disable-setting-cache* true]
              (mdb/with-application-db (mdb.connection/application-db
                                        driver/*driver*
                                        (persistent-data-source driver/*driver* db-name))
                (when-not (= driver/*driver* :h2)
                  (tx/create-db! driver/*driver* {:database-name db-name}))
                (initialize.db/load-snapshot-if-empty!)
                (cmd.test-util/seed-h2-dump-file! h2-file)
                (binding [copy/*copy-h2-database-details* true]
                  (load-from-h2/load-from-h2! h2-fixture-db-file)
                  (encryption-test/with-secret-key "89ulvIGoiYw6mNELuOoEZphQafnF/zYe+3vT+v70D1A="
                    ;; the fixture was loaded unencrypted; encrypt it under the key first (as `enable-encryption`
                    ;; does), otherwise the dump would hold data under an absent sentinel and its setup would refuse
                    (mdb.encryption/encrypt-db driver/*driver* (:data-source (mdb.connection/current-application-db)) nil)
                    (t2/insert! :model/Database {:engine          "h2"
                                                 :name            "normal-db"
                                                 :details         {:db "/tmp/test.db"}
                                                 :is_attached_dwh false})
                    (t2/insert! :model/Database {:engine          "h2"
                                                 :name            "attached-dwh"
                                                 :details         {:db "/tmp/test.db"}
                                                 :is_attached_dwh true})
                    (dump-to-h2/dump-to-h2! h2-file {:dump-plaintext? true, :keep-existing? true})))
                (with-open [target-conn (.getConnection (copy.h2/h2-data-source h2-file))]
                  (testing "preserves details when is_attached_dwh is not set"
                    (is (= "{\"db\":\"/tmp/test.db\"}"
                           (:details (first (jdbc/query {:connection target-conn}
                                                        (database-details-sql [:= :name "normal-db"])))))))
                  (testing "preserves details when is_attached_dwh is not set"
                    (is (= "{}"
                           (:details (first (jdbc/query {:connection target-conn}
                                                        (database-details-sql [:= :name "attached-dwh"]))))))))))))))))
