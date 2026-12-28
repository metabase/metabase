(ns metabase.driver.postgres.ddl-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.driver.ddl.interface :as ddl.i]
   [metabase.driver.postgres.ddl]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]))

(deftest persisted-tables-change-only-in-default-worktree-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (let [database   (driver.u/lib-database (mt/id))
            definition {:table-name "model_1" :field-definitions []}
            query      (lib/native-query (mt/metadata-provider) "SELECT 1")]
        (with-redefs [sql-jdbc.execute/do-with-connection-with-options (constantly {:state :success})]
          (doseq [[change change!] {"refresh"   #(ddl.i/refresh! :postgres database definition query)
                                    "unpersist" #(ddl.i/unpersist! :postgres database {:table_name "model_1"})}]
            (testing change
              (testing "is refused in a worktree"
                (mdb/with-worktree-scope worktree-id
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                        #"In a worktree, only transforms can write to databases"
                                        (change!)))))
              (testing "runs in the default worktree"
                (is (= {:state :success} (change!)))))))))))
