(ns metabase.cmd.load-and-dump-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase.app-db.connection :as mdb.connection]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.test-util :as mdb.test-util]
   [metabase.cmd.compare-h2-dbs-test-util :as compare-h2-dbs]
   [metabase.cmd.copy :as copy]
   [metabase.cmd.dump-to-h2 :as dump-to-h2]
   [metabase.cmd.load-from-h2 :as load-from-h2]
   [metabase.cmd.test-util :as cmd.test-util]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.test.initialize.db :as initialize.db]
   [metabase.util.i18n.impl :as i18n.impl]))

(set! *warn-on-reflection* true)

(defn- abs-path
  [path]
  (.getAbsolutePath (io/file path)))

(deftest load-and-dump-test
  (testing "Loading of data from h2 to DB and migrating back to H2"
    (let [h2-fixture-db-file @cmd.test-util/fixture-db-file-path
          h2-file            (abs-path "/tmp/out.db")
          db-name            "dump-test"]
      (mt/test-drivers #{:mysql :postgres :h2}
        (cmd.test-util/seed-h2-dump-file! h2-file)
        (let [data-source (mdb.test-util/->ClojureJDBCSpecDataSource
                           (if (= driver/*driver* :h2)
                             {:subprotocol "h2"
                              ;; no connection is open while the target of the dump is migrated
                              :subname     (format "mem:%s;DB_CLOSE_DELAY=120" (mt/random-name))
                              :classname   "org.h2.Driver"}
                             (let [details (tx/dbdef->connection-details driver/*driver* :db {:database-name db-name})]
                               (mdb/spec driver/*driver* details))))]
          (binding [config/*disable-setting-cache* true]
            (mdb/with-application-db (mdb.connection/application-db driver/*driver* data-source)
              (mt/with-dynamic-fn-redefs [i18n.impl/site-locale-from-setting (constantly nil)]
                (when-not (= driver/*driver* :h2)
                  (tx/create-db! driver/*driver* {:database-name db-name}))
                (initialize.db/load-snapshot-if-empty!)
                (binding [copy/*copy-h2-database-details* true]
                  (load-from-h2/load-from-h2! h2-fixture-db-file)
                  (dump-to-h2/dump-to-h2! h2-file {:keep-existing? true}))
                (is (not (compare-h2-dbs/different-contents?
                          h2-file
                          h2-fixture-db-file)))))))))))
