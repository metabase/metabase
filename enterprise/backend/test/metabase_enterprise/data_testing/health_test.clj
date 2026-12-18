(ns metabase-enterprise.data-testing.health-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase-enterprise.data-testing.health :as data-testing.health]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase.util.malli.registry :as mr]))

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

(deftest ^:parallel mutant-verdict-schema-test
  (testing "the response schema states exactly the keys each verdict has"
    (let [caught {:test_entity_id "a" :name "a" :expectations ["e1"]}]
      (doseq [[verdict valid?] [[{:verdict :killed :caught_by [caught]}           true]
                                [{:verdict :killed}                               false]
                                [{:verdict :killed :caught_by []}                 false]
                                [{:verdict :survived}                             true]
                                [{:verdict :survived :caught_by [caught]}         false]
                                [{:verdict :invalid :error {:message "refused"}}  true]
                                [{:verdict :invalid}                              false]
                                [{:verdict :invalid :error {:message "x"} :caught_by [caught]} false]]]
        (testing (pr-str verdict)
          (is (= valid? (mr/validate ::data-testing.schema/adhoc-run.mutant-verdict verdict)))
          (is (= valid? (mr/validate ::data-testing.schema/adhoc-run.mutant
                                     (assoc verdict :id "drop-where@6" :operator "drop-where" :diff "")))))))
    (testing "and `verdict` builds each of them"
      (doseq [outcomes [[[(test-named "a") {:status :failed :expectations ["e1"]}]]
                        [[(test-named "a") {:status :passed}]]
                        [[(test-named "a") {:status :invalid :message "refused"}]]]]
        (is (mr/validate ::data-testing.schema/adhoc-run.mutant-verdict
                         (data-testing.health/verdict outcomes)))))))
