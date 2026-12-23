(ns metabase.app-db.liquibase.rollback-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.liquibase.rollback :as rollback]))

(set! *warn-on-reflection* true)

(deftest ^:parallel rollback-failure-message-test
  (let [message (#'rollback/rollback-failure-message "64" ["c1" "c2"])]
    (testing "the message names the failed changesets"
      (is (re-find #"could not roll back changeset\(s\) c1, c2" message)))
    (testing "Liquibase commits after each changeset, so the message says that earlier steps may have persisted"
      (is (re-find #"may already have been committed" message)))))
