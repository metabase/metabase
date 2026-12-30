(ns metabase.app-db.liquibase.rollback-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.liquibase.rollback :as rollback]))

(set! *warn-on-reflection* true)

(deftest ^:parallel rollback-failure-message-test
  (testing "the rollback-failure message only claims 'left unchanged' where transactional DDL makes that true"
    (let [msg (fn [db-type] (#'rollback/rollback-failure-message db-type "64" ["c1" "c2"]))]
      (testing "every variant names the failed changesets"
        (doseq [db-type [:postgres :h2 :mysql]]
          (is (re-find #"could not roll back changeset\(s\) c1, c2" (msg db-type)) db-type)))
      (testing "Postgres rolls DDL back transactionally, so the database really is unchanged"
        (is (re-find #"left unchanged" (msg :postgres))))
      (testing "H2 and MySQL auto-commit DDL, so earlier steps may have persisted"
        (doseq [db-type [:h2 :mysql]]
          (is (not (re-find #"left unchanged" (msg db-type))) db-type)
          (is (re-find #"may (already )?have been committed" (msg db-type)) db-type))))))
