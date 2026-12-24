(ns metabase.sync.metadata-sync.login-test
  (:require
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.sync.metadata-sync.hashes :as hashes]
   [metabase.sync.metadata-sync.login :as login]
   [metabase.sync.metadata-sync.merge :as merge]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest the-default-schema-is-read-with-the-receivers-own-login-test
  (mt/with-temp [:model/Database {db-id :id} {:engine :h2 :details (:details (mt/db))}]
    (is (nil? (t2/select-one-fn :default_schema :model/Database :id db-id)))
    (login/read-values! db-id)
    (is (= "PUBLIC" (t2/select-one-fn :default_schema :model/Database :id db-id)))))

(defn- privilege [table-name & {:as privileges}]
  (merge {:role nil :schema "PUBLIC" :table table-name :select true :insert false :update false :delete false}
         privileges))

(defn- with-privileges!
  "Call `thunk` with a driver that lists `rows` as the privileges of the login, in one query. The driver has the
  feature `feature`, `:table-privileges` by default."
  ([rows thunk]
   (with-privileges! :table-privileges rows thunk))
  ([feature rows thunk]
   (with-redefs [driver/database-supports?           (fn [_driver f _database] (= feature f))
                 driver/current-user-table-privileges (fn [_driver _database & _] rows)]
     (thunk))))

(defn- writability [db-id]
  (t2/select-fn->fn :name :is_writable :model/Table :db_id db-id))

(deftest whether-a-table-is-writable-is-read-from-the-privileges-test
  (mt/with-temp [:model/Database {db-id :id} {}
                 :model/Table    _           {:db_id db-id :schema "PUBLIC" :name "orders"}
                 :model/Table    _           {:db_id db-id :schema "PUBLIC" :name "people"}
                 :model/Table    _           {:db_id db-id :schema "PUBLIC" :name "secret"}
                 :model/Table    _           {:db_id db-id :schema "PUBLIC" :name "half"}]
    (testing "a query that lists no privileges leaves every Table unknown"
      (with-privileges! [] #(login/read-values! db-id))
      (is (= {"orders" nil "people" nil "secret" nil "half" nil} (writability db-id))))
    (testing "or as it was: an empty list says nothing about the login, and sync does not trust one either"
      (t2/update! :model/Table {:db_id db-id :name "people"} {:is_writable true})
      (with-privileges! [] #(login/read-values! db-id))
      (is (= {"orders" nil "people" true "secret" nil "half" nil} (writability db-id))))
    (testing (str "a Table is writable with insert, update and delete; a Table the query does not list, or lists "
                  "only for a role, is not")
      (with-privileges! [(privilege "orders" :insert true :update true :delete true)
                         (privilege "people")
                         (privilege "half" :insert true :update true)
                         (assoc (privilege "secret" :insert true :update true :delete true) :role "admin")]
        #(login/read-values! db-id))
      (is (= {"orders" true "people" false "secret" false "half" false} (writability db-id))))))

(deftest whether-a-table-is-writable-is-read-as-sync-reads-it-test
  (testing "a driver that checks writability only, as MySQL does, gets it from the same privileges"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table    _           {:db_id db-id :schema "PUBLIC" :name "orders"}]
      (with-privileges! :metadata/table-writable-check
        [(privilege "orders" :insert true :update true :delete true)]
        #(login/read-values! db-id))
      (is (= {"orders" true} (writability db-id)))))
  (testing "a transform's output Table is never marked writable, as sync never does"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table    _           {:db_id db-id :schema "PUBLIC" :name "computed_out"
                                                :data_authority :computed :is_writable false}]
      (with-privileges! [(privilege "computed_out" :insert true :update true :delete true)]
        #(login/read-values! db-id))
      (is (= {"computed_out" false} (writability db-id))))))

(deftest a-write-of-is-writable-is-not-taken-for-an-edit-test
  (mt/with-temp [:model/Database {db-id :id}  {}
                 :model/Table    {orders :id} {:db_id db-id :schema "PUBLIC" :name "orders"}]
    ;; stamped earlier: a test runs in one transaction, where the app DB's now does not move
    (t2/update! (t2/table-name :model/Table) {:id orders} {:updated_at #t "2020-01-01T00:00:00Z"})
    (merge/store-hashes! :tables_hash [[orders "a-hash"]] {})
    (let [token-before (t2/select-one-fn :tables_token :model/MetadataSyncMergedHash :table_id orders)]
      (with-privileges! [(privilege "orders" :insert true :update true :delete true)]
        #(login/read-values! db-id))
      (testing "the write moves the Table's token"
        (is (true? (t2/select-one-fn :is_writable :model/Table :id orders)))
        (is (not= token-before (get (hashes/change-tokens [orders]) orders))))
      (testing "and the stored token moves with it, so the next request keeps the Table's hashes"
        (is (= (get (hashes/change-tokens [orders]) orders)
               (t2/select-one-fn :tables_token :model/MetadataSyncMergedHash :table_id orders)))))))

(deftest a-value-that-cannot-be-read-is-left-as-it-is-test
  (mt/with-temp [:model/Database {db-id :id} {:default_schema "mine"}
                 :model/Table    _           {:db_id db-id :schema "PUBLIC" :name "orders" :is_writable true}]
    (testing "a warehouse it cannot reach throws nothing and changes nothing"
      (with-redefs [driver/database-supports?           (fn [_ feature _] (= :table-privileges feature))
                    driver/current-user-table-privileges (fn [& _] (throw (ex-info "no warehouse" {})))]
        (login/read-values! db-id))
      (is (= "mine" (t2/select-one-fn :default_schema :model/Database :id db-id)))
      (is (true? (t2/select-one-fn :is_writable :model/Table :db_id db-id :name "orders"))))))
