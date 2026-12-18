(ns metabase-enterprise.data-testing.core-test
  "The coverage functions, on the cases of metabase-cli's `packages/cli/src/core/test-coverage.test.ts`, which computed
  coverage before the server did."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.core :as data-testing])
  (:import
   (java.time Instant)))

(set! *warn-on-reflection* true)

(deftest ^:parallel coverage-subject-test
  (testing (str "the cards, transforms, segments, measures and query actions of a graph are subjects, in kind then "
                "name order")
    (let [nodes [[:data-app {:id 3 :name "Project Linter" :slug "project-linter"}]
                 [:table {:id 40 :name "mart_linear_project" :display_name "Mart Linear Project"}]
                 [:snippet {:id 41 :name "a snippet"}]
                 [:dashboard {:id 42 :name "a dashboard"}]
                 [:action {:id 50 :name "Update a row" :type :implicit}]
                 [:action {:id 51 :name "Archive a project" :type :query}]
                 [:measure {:id 30 :name "open_findings"}]
                 [:segment {:id 20 :name "live_project"}]
                 [:card {:id 12 :name "liveProjects" :type :question}]
                 [:card {:id 11 :name "findings" :type :question}]
                 [:card {:id 13 :name "lint_compliance_rate" :type :metric}]
                 [:card {:id 14 :name "projects" :type :model}]
                 [:transform {:id 2 :name "stg_linear_project"}]
                 [:transform {:id 1 :name "mart_linear_project"}]]]
      (is (= [{:type :transform :kind :transform :id 1 :name "mart_linear_project"}
              {:type :transform :kind :transform :id 2 :name "stg_linear_project"}
              {:type :card :kind :model :id 14 :name "projects"}
              {:type :card :kind :metric :id 13 :name "lint_compliance_rate"}
              {:type :card :kind :question :id 11 :name "findings"}
              {:type :card :kind :question :id 12 :name "liveProjects"}
              {:type :segment :kind :segment :id 20 :name "live_project"}
              {:type :measure :kind :measure :id 30 :name "open_findings"}
              {:type :action :kind :action :id 51 :name "Archive a project"}]
             (map #(select-keys % [:type :kind :id :name])
                  (:entities
                   (data-testing/coverage (keep (fn [[entity-type row]] (data-testing/coverage-subject entity-type row))
                                                nodes)
                                          {}))))
          "an implicit action, a data app, a table, a snippet and a dashboard are no subjects"))))

(defn- start-time
  [id]
  (Instant/parse (format "2026-12-0%dT00:00:00Z" id)))

(defn- run
  [id status]
  {:id id :status status :start_time (start-time id)})

(defn- saved-test
  [id last-run]
  {:id id :name (str "test " id) :last_run last-run})

(defn- transform-tests
  "Saved tests of the transform with `transform-id`, as [[data-testing/subject-tests]] gives them."
  [transform-id & tests]
  {[:transform transform-id] (vec tests)})

(def ^:private subjects
  [{:type :transform :kind :transform :id 1 :name "a_passing"}
   {:type :transform :kind :transform :id 2 :name "b_failing"}
   {:type :transform :kind :transform :id 3 :name "c_unrun"}
   {:type :transform :kind :transform :id 4 :name "d_uncovered"}
   {:type :segment :kind :segment :id 20 :name "live_project"}])

(defn- statuses
  [coverage]
  (into {} (map (juxt :name :status)) (:entities coverage)))

(deftest ^:parallel coverage-status-test
  (testing "each subject's status comes from its tests' newest runs: a failure outranks a missing run"
    (let [coverage (data-testing/coverage subjects
                                          (merge (transform-tests 1 (saved-test 101 (run 1 :passed)))
                                                 (transform-tests 2
                                                                  (saved-test 102 (run 2 :passed))
                                                                  (saved-test 103 (run 3 :timeout))
                                                                  (saved-test 104 nil))
                                                 (transform-tests 3
                                                                  (saved-test 105 (run 4 :passed))
                                                                  (saved-test 106 (run 5 :started)))))]
      (is (= {"a_passing" :passing "b_failing" :failing "c_unrun" :unrun "d_uncovered" :uncovered
              "live_project" :uncovered}
             (statuses coverage)))
      (is (= [{:id 102 :name "test 102" :status :passed :last_run_id 2 :last_run_at (start-time 2)}
              {:id 103 :name "test 103" :status :timeout :last_run_id 3 :last_run_at (start-time 3)}
              {:id 104 :name "test 104" :status :never-run :last_run_id nil :last_run_at nil}]
             (:tests (second (:entities coverage))))))))

(deftest ^:parallel coverage-scope-test
  (testing "a test of a subject outside the subjects is left out"
    (is (= {"a_passing" :passing "b_failing" :uncovered "c_unrun" :uncovered "d_uncovered" :uncovered
            "live_project" :uncovered}
           (statuses (data-testing/coverage subjects
                                            (merge (transform-tests 1 (saved-test 101 (run 1 :passed)))
                                                   (transform-tests 99 (saved-test 199 (run 2 :failed)))))))))
  (testing "a test goes on the subject of its own type, not on another type's subject with the same id"
    (is (= [{:type :transform :kind :transform :id 7 :name "orders" :status :uncovered :test_count 0 :tests []}
            {:type :card :kind :model :id 7 :name "orders" :status :unrun :test_count 1
             :tests [{:id 70 :name "one row per order" :status :never-run :last_run_id nil :last_run_at nil}]}]
           (:entities (data-testing/coverage [{:type :card :kind :model :id 7 :name "orders"}
                                              {:type :transform :kind :transform :id 7 :name "orders"}]
                                             {[:card 7] [{:id 70 :name "one row per order" :last_run nil}]}))))))

(deftest ^:parallel coverage-summary-test
  (testing "subjects count by status, tests by their newest run, and both per kind"
    (is (= {:entities {:total 5 :covered 3 :uncovered 2 :passing 1 :failing 1 :unrun 1}
            :tests    {:total 5 :passed 1 :failed 1 :error 1 :timeout 0 :started 1 :never-run 1}
            :by_kind  {:transform {:entities 4 :covered 3 :tests 5}
                       :segment   {:entities 1 :covered 0 :tests 0}}}
           (:summary (data-testing/coverage subjects
                                            (merge (transform-tests 1 (saved-test 101 (run 1 :passed)))
                                                   (transform-tests 2
                                                                    (saved-test 102 (run 2 :failed))
                                                                    (saved-test 103 (run 3 :error)))
                                                   (transform-tests 3
                                                                    (saved-test 104 nil)
                                                                    (saved-test 105 (run 5 :started)))))))))
  (testing "failing subjects count under the subject statuses, failing tests under the run statuses"
    (is (= {:entities {:total 5 :covered 1 :uncovered 4 :passing 0 :failing 1 :unrun 0}
            :tests    {:total 2 :passed 0 :failed 2 :error 0 :timeout 0 :started 0 :never-run 0}}
           (select-keys (:summary (data-testing/coverage subjects
                                                         (transform-tests 2
                                                                          (saved-test 102 (run 2 :failed))
                                                                          (saved-test 103 (run 3 :failed)))))
                        [:entities :tests])))))
