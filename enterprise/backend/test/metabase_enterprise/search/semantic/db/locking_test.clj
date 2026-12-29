(ns metabase-enterprise.search.semantic.db.locking-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.search.semantic.db.connection :as semantic.db.connection]
   [metabase-enterprise.search.semantic.env :as semantic.env]
   [metabase-enterprise.search.semantic.test-util :as semantic.tu]
   [metabase.test :as mt]
   [toucan2.jdbc.options :as jdbc.options])
  (:import
   (java.sql SQLException)))

(set! *warn-on-reflection* true)

(use-fixtures :once #'semantic.tu/once-fixture)

(deftest migration-lock-wait-respects-the-query-timeout-test
  (mt/with-premium-features #{:semantic-search}
    (semantic.tu/with-test-db-defaults!
      (let [pgvector (semantic.env/get-pgvector-datasource!)
            locked   (promise)
            release  (promise)
            holder   (future
                       (semantic.db.connection/with-migrate-tx [_tx pgvector]
                         (deliver locked true)
                         (deref release 30000 nil)))]
        (try
          (is (true? (deref locked 10000 false)))
          (let [waiter (future
                         (binding [jdbc.options/*options* {:timeout 1}]
                           (try
                             (semantic.db.connection/with-migrate-tx [_tx pgvector]
                               :acquired)
                             (catch SQLException e
                               (.getSQLState e)))))]
            (is (= "57014" (deref waiter 10000 ::still-waiting))
                "the wait ends with a cancelled statement while the lock is still held"))
          (finally
            (deliver release true)
            @holder))))))
