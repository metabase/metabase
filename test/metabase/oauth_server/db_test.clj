(ns metabase.oauth-server.db-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.oauth-server.db :as oauth-server.db]
   [metabase.oauth-server.models.oauth-client-event :as client-event]
   [metabase.oauth-server.test-util :as oauth-server.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest partitioned-reads-match-one-statement-test
  (t2/with-transaction [_conn nil {:rollback-only true}]
    (let [user-id    (mt/user->id :rasta)
          client-ids (mapv (fn [_] (:client_id (oauth-server.tu/create-client!))) (range 5))]
      (doseq [client-id (take 3 client-ids)]
        (client-event/record-approval! user-id client-id))
      (testing "clients"
        (let [f #(set (oauth-server.db/oauth-clients-with-client-ids client-ids))]
          (is (= (set client-ids) (set (map :client_id (f)))))
          (is (= (f) (mt/with-partition-size 2 (f))))))
      (testing "latest approvals"
        (let [f #(oauth-server.db/latest-approval-times-by-client-id user-id client-ids)]
          (is (= (set (take 3 client-ids)) (set (keys (f)))))
          (is (= (f) (mt/with-partition-size 2 (f)))))))))
