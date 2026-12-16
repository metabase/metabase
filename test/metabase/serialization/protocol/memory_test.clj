(ns metabase.serialization.protocol.memory-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.protocol :as protocol]
   [metabase.serialization.protocol.memory :as protocol.memory]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db))

(deftest resolve-test
  (let [store (protocol.memory/store)
        pk    (fn [model ref] (:id (get (protocol/select-by-refs store model #{ref} nil) ref)))]
    (testing "a ref always resolves, to the same row"
      (is (pos-int? (pk :model/Card "a")))
      (is (= (pk :model/Card "a") (pk :model/Card "a")))
      (is (not= (pk :model/Card "a") (pk :model/Card "b"))))
    (testing "a primary key finds the row of its ref"
      (is (=? [{:id (pk :model/Card "a") :entity_id "a"}]
              (protocol/select-by-pks store :model/Card #{(pk :model/Card "a")} nil)))
      (is (= [] (protocol/select-by-pks store :model/Card #{Integer/MAX_VALUE} nil))))
    (testing "the row of a Field has the primary keys of its Table and parent Field"
      (is (=? {:name      "child"
               :table_id  (pk :model/Table ["db" "s" "t"])
               :parent_id (pk :model/Field ["db" "s" "t" "parent"])}
              (get (protocol/select-by-refs store :model/Field #{["db" "s" "t" "parent" "child"]} nil)
                   ["db" "s" "t" "parent" "child"]))))))

(deftest unconfirmed-test
  (let [store      (protocol.memory/store)
        refer-from (fn [referrer ref]
                     (protocol/select-by-refs (protocol.memory/referring-from store [:model/Card referrer])
                                              :model/Card #{ref} nil))]
    (refer-from "x" "a")
    (refer-from "y" "a")
    (refer-from "x" "b")
    (testing "the rows that were resolved, with what refers to them"
      (is (= {[:model/Card "a"] #{[:model/Card "x"] [:model/Card "y"]}
              [:model/Card "b"] #{[:model/Card "x"]}}
             (protocol.memory/unconfirmed store))))
    (testing "a confirmed row keeps its primary key and is not among them, even when resolved again"
      (is (= (get-in (refer-from "y" "a") ["a" :id])
             (protocol.memory/confirm! store [:model/Card "a"])))
      (refer-from "x" "a")
      (is (= {[:model/Card "b"] #{[:model/Card "x"]}} (protocol.memory/unconfirmed store))))))
