(ns metabase-enterprise.data-testing.health-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase-enterprise.data-testing.health :as data-testing.health]))

(set! *warn-on-reflection* true)

(defn- test-named
  "A test of a subject, as health takes it, with entity id and name `n`."
  [n]
  {:entity_id n :name n :passed? true :definition {:inputs [] :expectations []}})

(deftest ^:parallel verdict-test
  (let [failed  {:status :failed :expectations ["e1"]}
        invalid {:status :invalid :message "refused"}
        passed  {:status :passed}]
    (testing "a mutant is killed when a test fails, whatever the other tests did"
      (is (= {:verdict   :killed
              :caught_by [{:test_entity_id "a" :name "a" :expectations ["e1"]}]}
             (data-testing.health/verdict [[(test-named "a") failed] [(test-named "b") invalid]]))))
    (testing "invalid when no test fails and a run was refused or failed"
      (is (= {:verdict :invalid :error {:message "refused"}}
             (data-testing.health/verdict [[(test-named "a") passed] [(test-named "b") invalid]]))))
    (testing "survived when every test passes"
      (is (= {:verdict :survived}
             (data-testing.health/verdict [[(test-named "a") passed]]))))))

(deftest ^:parallel catch-rate-test
  (testing "killed over killed and survived; invalid mutants are left out"
    (is (= 0.75 (data-testing.health/catch-rate 3 1))))
  (testing "nil when no mutant was killed or survived"
    (is (nil? (data-testing.health/catch-rate 0 0)))))
