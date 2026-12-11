(ns metabase.queries.db-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.queries.db :as queries.db]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(deftest partitioned-reads-match-whole-reads-test
  (mt/with-temp [:model/Collection    {coll :id} {}
                 :model/Card          {c1 :id} {:collection_id coll}
                 :model/Card          {c2 :id} {:collection_id coll}
                 :model/Card          {c3 :id} {:collection_id coll}
                 :model/Card          {c4 :id} {}
                 :model/Card          {c5 :id} {}
                 :model/Dashboard     {d1 :id} {}
                 :model/DashboardCard _        {:dashboard_id d1 :card_id c1}
                 :model/DashboardCard _        {:dashboard_id d1 :card_id c2}
                 :model/DashboardCard _        {:dashboard_id d1 :card_id c2}
                 :model/DashboardCard {dc4 :id}  {:dashboard_id d1 :card_id c4}
                 :model/DashboardCardSeries _  {:dashboardcard_id dc4 :card_id c1 :position 0}
                 :model/DashboardCardSeries _  {:dashboardcard_id dc4 :card_id c3 :position 1}]
    (let [card-ids [c1 c2 c3 c4 c5]
          reads    {:vector-of-cards   #(set (map :id (queries.db/cards card-ids)))
                    :map-of-cards      #(queries.db/cards-by-ids card-ids)
                    :set-of-ids        #(queries.db/existing-card-ids card-ids)
                    :grouped-counts    #(set (queries.db/dashcard-counts-by-card card-ids))
                    :showing-dashcards #(set (map :id (queries.db/dashcards-showing-cards card-ids)))
                    :ids-in-collection #(queries.db/card-ids-in-collection card-ids coll)}]
      (doseq [[read-name read-fn] reads]
        (testing read-name
          (let [whole (read-fn)]
            (is (seq whole))
            (is (= whole (mt/with-partition-size 2
                           (read-fn))))))))))

(deftest set-reads-answer-nil-for-no-rows-test
  (testing "no matching row answers nil, as Toucan's set selects do"
    (is (nil? (queries.db/archived-document-ids #{Integer/MAX_VALUE})))
    (is (nil? (queries.db/implicit-action-ids-for-models [Integer/MAX_VALUE]))))
  (testing "no ids answers an empty set"
    (is (= #{} (queries.db/archived-document-ids #{})))
    (is (= #{} (queries.db/card-notification-ids-for-cards [])))))

(deftest positioned-reads-answer-root-rows-for-no-ids-test
  (mt/with-temp [:model/Collection {coll :id}  {}
                 :model/Card       {root :id}  {:collection_id nil :collection_position 1}
                 :model/Card       {inner :id} {:collection_id coll :collection_position 1}]
    (let [ids (set (map :id (queries.db/positioned-cards-in-collections [])))]
      (is (contains? ids root))
      (is (not (contains? ids inner))))))

(deftest card-runs-test
  ;; In whole seconds, because an app DB stores `started_at` with less precision than the clock gives.
  (let [now (t/truncate-to (t/offset-date-time) :seconds)
        run (fn [card-id hours-ago error]
              (cond-> {:card_id card-id :context :question :started_at (t/minus now (t/hours hours-ago))}
                error (assoc :error error)))]
    (mt/with-temp [:model/Card           {card-id :id}  {}
                   :model/Card           {other-id :id} {}
                   :model/QueryExecution _ (run card-id 3 nil)
                   :model/QueryExecution _ (run card-id 2 "older error")
                   :model/QueryExecution _ (run card-id 1 "newest error")
                   ;; A run that only computes the goal of a chart is not a run of the card itself.
                   :model/QueryExecution _ (assoc (run card-id 0 "goal error") :context :dynamic-goal)
                   :model/QueryExecution _ (assoc (run card-id 0 nil) :context :dynamic-goal)
                   :model/QueryExecution _ (run other-id 0 nil)]
      (testing "the newest runs of the card, newest first, up to the limit"
        (is (= ["newest error" "older error"]
               (map :error (queries.db/card-newest-runs card-id 2)))))
      (testing "the newest successful run of the card, not of another card"
        (is (= (t/instant (t/minus now (t/hours 3)))
               (t/instant (queries.db/card-newest-success-started-at card-id))))))))
