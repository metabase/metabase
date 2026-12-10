(ns metabase-enterprise.dependencies.db-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.models.analysis-finding :as models.analysis-finding]
   [metabase-enterprise.dependencies.models.analysis-finding-error :as models.analysis-finding-error]
   [metabase-enterprise.dependencies.models.analysis-finding-status :as models.analysis-finding-status]
   [metabase.collections.core :as collections]
   [metabase.events.test-util :as events.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest ^:synchronized reads-and-deletes-over-partitions-test
  (mt/with-temp [:model/Card {card1 :id} {:type :question}
                 :model/Card {card2 :id} {:type :model}
                 :model/Card {card3 :id} {:type :metric}]
    (let [card-ids [card1 card2 card3]]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (t2/delete! :model/Dependency :from_entity_type :card :from_entity_id [:in card-ids])
        (t2/insert! :model/Dependency (for [card-id card-ids]
                                        {:from_entity_type :card :from_entity_id card-id
                                         :to_entity_type   :table :to_entity_id (mt/id :venues)}))
        (testing "a map from partitions"
          (is (= {card1 :question card2 :model card3 :metric}
                 (dependencies.db/card-types-by-id card-ids)
                 (mt/with-partition-size 2 (dependencies.db/card-types-by-id card-ids)))))
        (testing "rows from partitions"
          (is (= (set (map :id (dependencies.db/dependencies-from-entities :card card-ids)))
                 (set (map :id (mt/with-partition-size 2 (dependencies.db/dependencies-from-entities :card card-ids))))))
          (is (= 3 (count (mt/with-partition-size 2 (dependencies.db/dependencies-from-entities :card card-ids))))))
        (testing "a set from partitions"
          (is (= (dependencies.db/internal-remap-field-ids [(mt/id :venues :id) (mt/id :venues :name) (mt/id :venues :price)])
                 (mt/with-partition-size 2 (dependencies.db/internal-remap-field-ids [(mt/id :venues :id)
                                                                                      (mt/id :venues :name)
                                                                                      (mt/id :venues :price)])))))
        (testing "a delete count summed over partitions"
          (is (= 3 (mt/with-partition-size 2 (dependencies.db/delete-dependencies-for-entities! :card card-ids))))
          (is (= [] (dependencies.db/dependencies-from-entities :card card-ids))))))))

(deftest ^:synchronized visible-dependents-of-types-named-by-strings-test
  (mt/with-temp [:model/Card {card-id :id} {}]
    (t2/with-transaction [_conn nil {:rollback-only true}]
      (t2/insert! :model/Dependency {:from_entity_type :card :from_entity_id card-id
                                     :to_entity_type   :table :to_entity_id (mt/id :venues)})
      (let [card-dependents (fn [types]
                              (->> (dependencies.db/dependency-edges
                                    {:src-type                :to_entity_type
                                     :src-id                  :to_entity_id
                                     :dst-type                :from_entity_type
                                     :dst-id                  :from_entity_id
                                     :entity-type             :table
                                     :entity-ids              [(mt/id :venues)]
                                     :destination-restriction {:visible {:user-id       (mt/user->id :crowberto)
                                                                         :is-superuser? true}
                                                               :types   types}
                                     :source-restriction      nil})
                                   (filter #(= card-id (:from_entity_id %)))
                                   (map (juxt :from_entity_type :from_entity_id))
                                   set))]
        (testing "a readable dependent of a type named by a keyword"
          (is (= #{[:card card-id]} (card-dependents #{:card}))))
        (testing "a readable dependent of a type named by a string"
          (is (= #{[:card card-id]} (card-dependents #{"card"}))))))))

(deftest ^:synchronized card-states-lock-in-id-order-test
  (mt/with-temp [:model/Card {card1 :id} {}
                 :model/Card {card2 :id} {}
                 :model/Card {card3 :id} {}]
    (let [ids         [card3 card1 card2]
          locked-ids  (fn [] (t2/with-transaction [_conn nil {:rollback-only true}]
                               (vec (keys (dependencies.db/card-states ids true)))))]
      (testing "rows read and locked in ascending id order"
        (is (= (sort ids) (locked-ids))))
      (testing "partitions taken from ascending ids, each read in id order"
        (is (= (sort ids) (mt/with-partition-size 2 (locked-ids))))))))

(defn- finding-error-row [card-id]
  {:analyzed_entity_type "card" :analyzed_entity_id card-id :error_type "syntax-error"})

(defn- insert-findings! [card-ids]
  (dependencies.db/upsert-findings! :card (zipmap card-ids (repeat true)))
  (t2/insert! :model/AnalysisFindingError (mapv finding-error-row card-ids))
  (t2/insert! :model/AnalysisFindingStatus
              (mapv (fn [id] {:entity_type "card" :entity_id id :stale 0 :analysis_version 1}) card-ids)))

(defn- remaining [card-ids]
  {:findings (t2/count :model/AnalysisFinding :entity_type "card" :entity_id [:in card-ids])
   :errors   (t2/count :model/AnalysisFindingError :analyzed_entity_type "card" :analyzed_entity_id [:in card-ids])
   :statuses (t2/count :model/AnalysisFindingStatus :entity_type "card" :entity_id [:in card-ids])})

(deftest ^:synchronized analysis-deletes-over-partitions-test
  (mt/with-temp [:model/Card {card1 :id} {}
                 :model/Card {card2 :id} {}
                 :model/Card {card3 :id} {}]
    (let [card-ids [card1 card2 card3]]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (insert-findings! card-ids)
        (testing "premise: the rows are there"
          (is (= {:findings 3 :errors 3 :statuses 3} (remaining card-ids))))
        (testing "the status ids come in id order, up to the batch size"
          (is (= (take 2 (sort (t2/select-fn-vec :entity_id :model/AnalysisFindingStatus :entity_type "card")))
                 (dependencies.db/analysis-finding-status-entity-ids :card 2))))
        (testing "deletes sum their counts over partitions"
          (is (= 3 (mt/with-partition-size 2
                     (models.analysis-finding-error/delete-errors-for-entities! :card card-ids))))
          (is (= 3 (mt/with-partition-size 2 (models.analysis-finding/delete-analysis-findings! :card card-ids))))
          (is (= 3 (mt/with-partition-size 2
                     (models.analysis-finding-status/delete-analysis-finding-statuses! :card card-ids))))
          (is (= {:findings 0 :errors 0 :statuses 0} (remaining card-ids))))))))

(deftest ^:synchronized analysis-delete-statement-counts-test
  (mt/with-temp [:model/Card {c1 :id} {} :model/Card {c2 :id} {} :model/Card {c3 :id} {}
                 :model/Card {c4 :id} {} :model/Card {c5 :id} {} :model/Card {c6 :id} {}]
    (doseq [[write! label] [[models.analysis-finding-error/delete-errors-for-entities! "errors"]
                            [models.analysis-finding/delete-analysis-findings! "findings"]]]
      (testing (str "deleting the " label " of 2 entities runs as many statements as deleting those of 6")
        (let [counted (fn [ids]
                        (t2/with-transaction [_conn nil {:rollback-only true}]
                          (insert-findings! ids)
                          (events.tu/statement-count! #(write! :card ids))))]
          (counted [c1])
          (is (= (counted [c1 c2]) (counted [c1 c2 c3 c4 c5 c6]))))))))

(deftest ^:synchronized mark-dependents-of-type-over-partitions-test
  (mt/with-temp [:model/Card {card1 :id} {}
                 :model/Card {card2 :id} {}
                 :model/Card {card3 :id} {}
                 :model/Card {other :id} {}]
    (let [tables    [(mt/id :venues) (mt/id :users) (mt/id :orders)]
          card-ids  [card1 card2 card3]
          stale-of  (fn [ids] (into {} (t2/select-fn-vec (juxt :entity_id :stale) :model/AnalysisFindingStatus
                                                         :entity_type "card" :entity_id [:in ids])))]
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (t2/insert! :model/Dependency (for [[card-id table-id] (map vector card-ids tables)]
                                        {:from_entity_type :card :from_entity_id card-id
                                         :to_entity_type   :table :to_entity_id table-id}))
        (t2/insert! :model/AnalysisFindingStatus
                    (for [id (cons other card-ids)]
                      {:entity_type "card" :entity_id id :stale 0 :analysis_version 1}))
        (mt/with-partition-size 2
          (dependencies.db/mark-dependents-of-type-analysis-finding-statuses-stale! :card :table (set tables)))
        (testing "the dependents of every partition of the entities are marked, and nothing else"
          (is (= {card1 1 card2 1 card3 1 other 0} (stale-of (cons other card-ids)))))))))

(deftest job-and-failure-lists-leave-sandbox-questions-out-test
  (mt/with-temp [:model/Card {card :id}    {:collection_id (collections/sandbox-questions-collection-id)}
                 :model/Card {control :id} {}]
    (t2/with-transaction [_conn nil {:rollback-only true}]
      (t2/delete! :model/DependencyStatus :entity_type :card :entity_id [:in [card control]])
      (t2/insert! :model/DependencyStatus (for [id [card control]]
                                            {:entity_type :card, :entity_id id, :terminal true}))
      (testing "the entities whose analysis failed"
        (let [found (into #{} (map :id) (dependencies.db/failed-analysis-entities :card {}))]
          (is (contains? found control))
          (is (not (contains? found card)))))
      (testing "the entities the jobs take"
        (doseq [opts [{:reported-only? true} {:user-mbql-only? true}]]
          (testing opts
            (let [found (into #{} (map :entity_id) (#'dependencies.db/pending-statuses
                                                    :card :model/AnalysisFindingStatus 100000 1 opts))]
              (is (contains? found control))
              (is (not (contains? found card))))))))))
