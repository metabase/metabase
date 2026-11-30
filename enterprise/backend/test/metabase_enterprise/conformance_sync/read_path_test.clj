(ns metabase-enterprise.conformance-sync.read-path-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.conformance-sync.test-util :as tu]
   [metabase.parameters.chain-filter :as chain-filter]
   [metabase.parameters.field :as params.field]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.sync.core :as sync]
   [metabase.sync.field-values :as sync.field-values]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(defn- create-tenant-orders!
  "Create the schema `tenant` with an `orders` Table of one row."
  [tenant status amount]
  (tu/exec! (format "CREATE SCHEMA \"%s\";" tenant)
            (format "CREATE TABLE \"%s\".\"orders\" (\"id\" INTEGER, \"status\" VARCHAR, \"amount\" INTEGER);" tenant)
            (format "INSERT INTO \"%s\".\"orders\" (\"id\", \"status\", \"amount\") VALUES (1, '%s', %d);"
                    tenant status amount)))

(defn- create-partition!
  "Create the Table `table-name` (`id`, `category`) with one row for each of `categories`."
  [table-name & categories]
  (tu/exec! (format "CREATE TABLE \"%s\" (\"id\" INTEGER, \"category\" VARCHAR);" table-name))
  (doseq [[i category] (map-indexed vector categories)]
    (tu/exec! (format "INSERT INTO \"%s\" (\"id\", \"category\") VALUES (%d, '%s');" table-name i category))))

(defmacro ^:private with-query-access-to
  "Run `body` with All Users able to view the database and to query only the Table with `table-id`."
  [table-id & body]
  `(mt/with-no-data-perms-for-all-users!
     (data-perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
     (data-perms/set-table-permission! (perms/all-users-group) ~table-id :perms/create-queries :query-builder)
     ~@body))

(deftest member-field-hides-fingerprint-of-unreadable-canonical-table-test
  (tu/with-blank-db
    (create-tenant-orders! "tenant_a" "paid" 999999)
    (create-tenant-orders! "tenant_b" "pending" 7)
    (sync/sync-database! (mt/id))
    (let [[canonical member] (sort-by (comp some? :canonical_field_id)
                                      [(tu/field "tenant_a" "orders" "amount") (tu/field "tenant_b" "orders" "amount")])
          member-table       (:table_id member)]
      (is (= (:id canonical) (:canonical_field_id member)))
      (is (some? (:fingerprint canonical)))
      (with-query-access-to member-table
        (testing "the user cannot read the Canonical Field"
          (mt/user-http-request :rasta :get 403 (str "field/" (:id canonical))))
        (testing "GET /api/field/:id does not give the Member Field the fingerprint of the other schema"
          (is (not= (:fingerprint canonical)
                    (:fingerprint (mt/user-http-request :rasta :get 200 (str "field/" (:id member)))))))
        (testing "GET /api/table/:id/query_metadata does not give it either"
          (is (not= (:fingerprint canonical)
                    (->> (mt/user-http-request :rasta :get 200 (format "table/%d/query_metadata" member-table))
                         :fields
                         (some #(when (= (:id member) (:id %)) %))
                         :fingerprint))))))))

(deftest shared-field-values-show-only-readable-shards-test
  (tu/with-blank-db
    (create-tenant-orders! "tenant_a" "paid" 1)
    (create-tenant-orders! "tenant_b" "pending" 2)
    (sync/sync-database! (mt/id))
    (mt/user-http-request :crowberto :put 200 (str "field/" (:id (tu/field "tenant_b" "orders" "status"))) {:is_shared true})
    (tu/api-values (:id (tu/field "tenant_b" "orders" "status")))
    (sync.field-values/update-field-values! (mt/id))
    (let [canonical (first (filter (comp nil? :values_source_field_id)
                                   [(tu/field "tenant_a" "orders" "status") (tu/field "tenant_b" "orders" "status")]))
          own-value (if (= (:id canonical) (:id (tu/field "tenant_a" "orders" "status"))) "paid" "pending")]
      (is (= ["paid" "pending"] (tu/field-values (:id canonical))))
      (with-query-access-to (:table_id canonical)
        (testing "a user who can query one shard gets only the values of that shard"
          (is (= [[own-value]]
                 (:values (mt/user-http-request :rasta :get 200 (format "field/%d/values" (:id canonical)))))))))))

(deftest chain-filter-follows-values-source-field-test
  (tu/with-blank-db
    (create-partition! "events_01" "old")
    (sync/sync-database! (mt/id))
    (is (= [["old"]] (tu/api-values (:id (tu/field "PUBLIC" "events_01" "category")))))
    (tu/exec! "UPDATE \"events_01\" SET \"category\" = 'new';")
    (create-partition! "events_02" "b")
    (sync/sync-database! (mt/id))
    (tu/api-values (:id (tu/field "PUBLIC" "events_01" "category")))
    (sync.field-values/update-field-values! (mt/id))
    (let [member (tu/field "PUBLIC" "events_01" "category")]
      (is (some? (:values_source_field_id member)))
      (mt/with-test-user :crowberto
        (testing "the dashboard filter shows the same values as GET /api/field/:id/values"
          (is (= (:values (params.field/field->values member))
                 (:values (chain-filter/chain-filter (:id member) nil)))))))))

(deftest partition-field-values-show-only-readable-partitions-test
  (tu/with-blank-db
    (create-partition! "events_01" "a")
    (create-partition! "events_02" "b")
    (sync/sync-database! (mt/id))
    (tu/api-values (:id (tu/field "PUBLIC" "events_02" "category")))
    (sync.field-values/update-field-values! (mt/id))
    (let [canonical (tu/field "PUBLIC" "events_02" "category")
          member    (tu/field "PUBLIC" "events_01" "category")]
      (is (= (:id canonical) (:values_source_field_id member)))
      (testing "the Canonical Field holds the values of both partitions"
        (is (= ["a" "b"] (tu/field-values (:id canonical)))))
      (testing "a user who can query all partitions gets them through the Member Field"
        (is (= [["a"] ["b"]] (tu/api-values (:id member)))))
      (testing "a user who can query one partition gets only the values of that partition"
        (with-query-access-to (:table_id canonical)
          (is (= [["b"]]
                 (:values (mt/user-http-request :rasta :get 200 (format "field/%d/values" (:id canonical)))))))
        (with-query-access-to (:table_id member)
          (is (= [["a"]]
                 (:values (mt/user-http-request :rasta :get 200 (format "field/%d/values" (:id member)))))))))))
