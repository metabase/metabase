(ns metabase.core.mysql8-shards-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.test-runner :as test-runner]))

(def ^:private migration-tag :mb/app-db-migrations-test)

(def ^:private common-options
  {:only              "test"
   :namespace-pattern #"metabase\.app-db\..*"
   :exclude-tags      [:mb/driver-tests :mb/transforms-python-test :mb/old-migrations-test]})

(defn- test-ids [options]
  (mapv symbol (test-runner/find-tests options)))

(defn- moved-test? [test-id]
  (= "metabase.app-db.custom-migrations-test" (namespace test-id)))

(deftest ^:parallel mysql8-app-db-shards-test
  (let [part1 (assoc common-options :only-tags [migration-tag])
        part3 (-> common-options
                  (update :exclude-tags conj migration-tag)
                  (assoc :partition/total 3 :partition/index 1))
        base1 (test-ids part1)
        base3 (test-ids part3)
        moved (filterv moved-test? base1)
        new1  (test-ids (assoc part1 :mysql8-app-db-shard :migrations))
        new3  (test-ids (assoc part3 :mysql8-app-db-shard :regular))]
    (is (seq moved))
    (is (seq base3))
    (testing "Only eligible tests from the exact namespace move, leaving both base orders intact"
      (is (= (remove moved-test? base1) new1))
      (is (= base3 (remove moved-test? new3)))
      (is (= (frequencies moved) (frequencies (filter moved-test? new3)))))
    (testing "A resumed run does not re-add a test that already passed"
      (let [passed (first moved)]
        (is (= (frequencies (remove #{passed} moved))
               (->> (assoc part3 :mysql8-app-db-shard :regular :ignored {:vars #{(str passed)}})
                    test-ids
                    (filter moved-test?)
                    frequencies)))))
    (testing "Explicit rerun and profiling targets bypass the shard selection"
      (let [only [(first moved) 'metabase.app-db.custom-migrations.llm-providers-test]]
        (doseq [shard [:migrations :regular]]
          (is (= (test-ids {:only only})
                 (test-ids {:only only :mysql8-app-db-shard shard}))))))))
