(ns metabase.xrays.transforms.core-test
  (:require
   [clojure.test :refer :all]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.xrays.domain-entities.specs :as de.specs]
   [metabase.xrays.test-util.domain-entities :refer [with-test-domain-entity-specs]]
   [metabase.xrays.test-util.transforms :refer [with-test-transform-specs]]
   [metabase.xrays.transforms.core :as tf]
   [metabase.xrays.transforms.specs :as tf.specs]
   [toucan2.core :as t2]))

(use-fixtures :once
  (fixtures/initialize :db)
  ;; make sure test data is initialized, we don't want to do it inside the rollback-only transactions
  (fn [thunk]
    (mt/db)
    (thunk)))

(use-fixtures :each (fn [thunk]
                      (t2/with-transaction [_conn nil {:rollback-only true}]
                        (thunk))))

(deftest ^:parallel tableset-test
  (testing "Can we get a tableset for a given schema?"
    (is (= (t2/select-pks-set :model/Table :db_id (mt/id) :schema "PUBLIC")
           (set (map u/the-id (#'tf/tableset (mt/id) "PUBLIC")))))))

(deftest ^:parallel find-tables-with-domain-entity-test
  (with-test-domain-entity-specs
    (testing "Can we filter a tableset by domain entity?"
      (is (= [(mt/id :venues)]
             (map u/the-id (#'tf/find-tables-with-domain-entity (#'tf/tableset (mt/id) "PUBLIC")
                                                                (@de.specs/*domain-entity-specs* "Venues"))))))))

(deftest ^:parallel find-tables-with-domain-entity-test-2
  (with-test-domain-entity-specs
    (testing "Gracefully handle no-match"
      (with-test-domain-entity-specs
        (is (= nil
               (not-empty
                (#'tf/find-tables-with-domain-entity [] (@de.specs/*domain-entity-specs* "Venues")))))))))

(deftest ^:parallel tables-matching-requirements-test
  (testing "Can we find a table set matching requirements of a given spec?"
    (with-test-transform-specs
      (with-test-domain-entity-specs
        (is (= [(mt/id :venues)]
               (map u/the-id (#'tf/tables-matching-requirements (#'tf/tableset (mt/id) "PUBLIC")
                                                                (first @tf.specs/*transform-specs*)))))))))

(deftest ^:parallel correct-transforms-for-table-test
  (testing "Can we find the right transform(s) for a given table"
    (with-test-transform-specs
      (with-test-domain-entity-specs
        (is (= "Test transform"
               (-> (tf/candidates (t2/select-one :model/Table :id (mt/id :venues)))
                   first
                   :name)))))))
